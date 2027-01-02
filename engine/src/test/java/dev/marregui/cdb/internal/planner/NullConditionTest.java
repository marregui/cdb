package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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

/// A condition that is NULL, or a NULL alone where a condition stands, keeps no row and takes no branch, as in
/// PostgreSQL.
class NullConditionTest {

    @TempDir
    private Path root;
    private Cdb cdb;

    /// A table of two rows, the second without a value.
    @BeforeEach
    void open() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE t (id LONG, l LONG, n TIMESTAMP_NS, doc JSON)");
        cdb.run("INSERT INTO t VALUES (1, 5, '2026-01-01'::TIMESTAMP_NS, JSON: [1, 2]), (2, NULL, NULL, NULL)");
    }

    /// Closes the test's database.
    @AfterEach
    void close() {
        cdb.close();
    }

    /// A NULL alone is BOOLEAN where a condition stands, so the statement runs and keeps no row.
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT id FROM t WHERE NULL",
        "SELECT id FROM t WHERE NOT NULL",
        "SELECT id FROM t WHERE NULL AND NULL",
        "SELECT id FROM t WHERE NULL OR id > 5",
        "SELECT l, count(*) FROM t GROUP BY l HAVING NULL",
        "SELECT a.id FROM t a JOIN t b ON NULL",
        "SELECT id FROM t CROSS JOIN json_each(doc) e WHERE NULL",
        "SELECT id FROM t JOIN json_each(doc) e ON NULL",
    })
    void nullAloneKeepsNoRow(final String sql) {
        assertThat(cdb.run(sql).rowCount()).as(sql).isZero();
    }

    /// UPDATE and DELETE by a NULL change nothing.
    @Test
    void nullAloneChangesNothing() {
        cdb.run("UPDATE t SET l = 9 WHERE NULL");
        cdb.run("DELETE FROM t WHERE NULL");
        assertThat(rows("SELECT id, l FROM t ORDER BY id")).containsExactly("1 5", "2 null");
    }

    /// The value of a CASE and of the logical operators over a NULL.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "CASE NULL WHEN NULL THEN 1 ELSE 2 END | 2",
        "CASE l WHEN NULL THEN 1 WHEN 5 THEN 3 ELSE 2 END | 3 2",
        "CASE WHEN NULL THEN 1 ELSE 2 END | 2",
        "CASE WHEN NULL THEN 1 END | null",
        "CASE WHEN l = NULL THEN 1 WHEN l != 5 THEN 3 ELSE 2 END | 2",
        "NOT NULL | null",
        "NULL AND false | false",
        "NULL OR true | true",
        "NULL OR NULL | null",
        "NOT (l = 5) | false null",
    })
    void valueOf(final String expression, final String expected) {
        final List<String> rows = rows("SELECT (" + expression + ")::VARCHAR FROM t ORDER BY id");
        final List<String> both = List.of(expected.split(" "));
        assertThat(rows).as(expression).containsExactly(both.getFirst(), both.getLast());
    }

    /// Intervals that hold no instant of a TIMESTAMP_NS are false for an instant and NULL for a NULL, so neither they
    /// nor their negation keeps the row without one.
    @Test
    void intervalsThatHoldNoInstant() {
        assertThat(rows("SELECT n IN '9999-01-01' FROM t ORDER BY id")).containsExactly("false", "null");
        assertThat(rows("SELECT id FROM t WHERE n NOT IN '9999-01-01'")).containsExactly("1");
        cdb.run("CREATE TABLE d (ts TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO d VALUES ('2026-01-01'::TIMESTAMP_NS)");
        assertThat(rows("SELECT ts IN '9999-01-01' FROM d")).containsExactly("false");
    }

    /// A text is no key of GROUP BY, wherever it stands, and a constant expression still is one.
    @Test
    void textConstantIsNoKey() {
        for (final String keys : List.of("'z'", "l, 'z'")) {
            assertThatThrownBy(() -> cdb.run("SELECT count(*) FROM t GROUP BY " + keys)).as(keys)
                    .isInstanceOf(CdbException.class).hasMessageStartingWith("cannot group by a text constant");
        }
        assertThat(rows("SELECT count(*) FROM t GROUP BY 'z' || 'y'")).containsExactly("2");
    }

    /// The rows of a set operation are of no table, so its ORDER BY takes a name alone.
    @Test
    void orderOfASetOperationByAName() {
        assertThat(rows("SELECT id FROM t UNION SELECT 3 FROM t ORDER BY id DESC")).containsExactly("3", "2", "1");
        assertThatThrownBy(() -> cdb.run("SELECT id FROM t UNION SELECT 3 FROM t ORDER BY t.id"))
                .isInstanceOf(CdbException.class).hasMessage("cannot find order column [column=t.id]");
        assertThatThrownBy(() -> cdb.run("SELECT id FROM t UNION SELECT 3 FROM t ORDER BY l"))
                .isInstanceOf(CdbException.class).hasMessage("cannot find order column [column=l]");
    }

    private List<String> rows(final String sql) {
        final CdbResult result = cdb.run(sql);
        final List<String> rows = new ArrayList<>();
        for (int i = 0; i < result.rowCount(); i++) {
            final List<String> values = new ArrayList<>();
            for (int c = 0; c < result.columnCount(); c++) {
                values.add(text(result, i, c));
            }
            rows.add(String.join(" ", values));
        }
        return rows;
    }

    private static String text(final CdbResult result, final int row, final int column) {
        if (result.isNull(row, column)) {
            return "null";
        }
        return switch (result.type(column)) {
            case BOOLEAN -> Boolean.toString(result.getBoolean(row, column));
            case LONG -> Long.toString(result.getLong(row, column));
            default -> result.getText(row, column);
        };
    }
}
