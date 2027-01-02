package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.CdbResult;

import static org.assertj.core.api.Assertions.assertThat;

/// Where cdb answers as QuestDB does and the reference of [SqlDifferentialTest] does not, in the smallest statement of
/// each: `docs/cdb-sql.md` states both, and the generator does not write them.
class SqlQuestDbRulesTest {

    // a commit is answered before its log is forced: the test data need not survive a power cut
    private static final long LOG_FORCE_MILLIS = 1_000L;

    @TempDir
    static Path root;
    private static Cdb cdb;

    @AfterAll
    static void close() {
        cdb.close();
    }

    @BeforeAll
    static void open() {
        cdb = Cdb.open(root, new CdbOptions(LOG_FORCE_MILLIS));
        cdb.run("CREATE TABLE t (l LONG, d DOUBLE, v VARCHAR)");
        cdb.run("INSERT INTO t VALUES (1, 0.0, ''), (2, -0.0, 'a')");
    }

    /// `=` finds 0.0 and -0.0 equal; DISTINCT, GROUP BY, the set operators and count(DISTINCT) keep the two apart.
    @Test
    void theTwoZerosAreEqualAndTwoGroups() {
        assertThat(cdb.run("SELECT d FROM t WHERE d = 0.0").rowCount()).isEqualTo(2);
        assertThat(cdb.run("SELECT DISTINCT d FROM t").rowCount()).as("DISTINCT").isEqualTo(2);
        assertThat(cdb.run("SELECT d, count() FROM t GROUP BY d").rowCount()).as("GROUP BY").isEqualTo(2);
        assertThat(cdb.run("SELECT d FROM t WHERE l = 1 UNION SELECT d FROM t WHERE l = 2").rowCount())
                .as("UNION").isEqualTo(2);
        assertThat(cdb.run("SELECT count(DISTINCT d) FROM t").getLong(0, 0)).as("count(DISTINCT)").isEqualTo(2);
    }

    /// Halfway between two numbers `round(x)` of a column goes to the even one and of a written number away from zero,
    /// as `round(x, n)` does of either.
    @Test
    void roundTakesATieOfAColumnToTheEvenNumber() {
        final CdbResult rounded = cdb.run("SELECT round(l + 1.5), round(l + 1.5, 0), round(-2.5), round(2.5)"
                + " FROM t WHERE l = 1");
        assertThat(rounded.getDouble(0, 0)).isEqualTo(2.0);
        assertThat(rounded.getDouble(0, 1)).isEqualTo(3.0);
        assertThat(rounded.getDouble(0, 2)).isEqualTo(-3.0);
        assertThat(rounded.getDouble(0, 3)).isEqualTo(3.0);
    }
}
