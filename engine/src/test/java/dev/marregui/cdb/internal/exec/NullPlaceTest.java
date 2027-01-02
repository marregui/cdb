package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;

import static dev.marregui.cdb.internal.exec.SqlRows.rows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The order of a query's rows and which of them come: NULL as the largest value or where `NULLS FIRST` and `NULLS
/// LAST` put it, for every type, and `LIMIT` with `OFFSET`. The expected answers are PostgreSQL's.
class NullPlaceTest {

    private static final List<String> COLUMNS = List.of("l", "d", "b", "s", "v", "u", "m", "n");

    @TempDir
    static Path root;

    private static Cdb cdb;

    /// Row 2 holds the largest value of every column and row 3 the smallest; rows 1 and 4 hold none. `names` has the
    /// words as columns that are keywords only in their clause.
    @BeforeAll
    static void write() {
        cdb = Cdb.open(root);
        cdb.run("""
                CREATE TABLE t (ts TIMESTAMP, k LONG, l LONG, d DOUBLE, b BOOLEAN, s SYMBOL, v VARCHAR, u UUID,
                m TIMESTAMP, n TIMESTAMP_NS) TIMESTAMP(ts) PARTITION BY DAY""");
        cdb.run("""
                INSERT INTO t VALUES
                ('2026-11-15T01:00:00Z', 1, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL),
                ('2026-11-15T02:00:00Z', 2, 9, 9.5, true, 'z', 'z', 'ffffffff-1111-1111-1111-111111111111',
                '2026-11-15T09:00:00Z', '2026-11-15T09:00:00.000000001Z'),
                ('2026-11-15T03:00:00Z', 3, -9, -9.5, false, 'a', 'a', '11111111-1111-1111-1111-111111111111',
                '2026-11-15T01:30:00Z', '2026-11-15T01:30:00.000000001Z'),
                ('2026-11-15T04:00:00Z', 4, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)""");
        cdb.run("CREATE TABLE names (ts TIMESTAMP, offset LONG, nulls LONG, symmetric LONG, unknown LONG)"
                + " TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO names VALUES ('2026-11-15T01:00:00Z', 1, 30, 1, 5),"
                + " ('2026-11-15T02:00:00Z', 2, 20, 3, 6), ('2026-11-15T03:00:00Z', 3, 10, 5, 7)");
    }

    /// Closes the database.
    @AfterAll
    static void close() {
        cdb.close();
    }

    /// An `ASOF JOIN` finds the same row wherever its right side's NULL timestamps stand: they match nothing.
    @ParameterizedTest
    @ValueSource(strings = {"", " NULLS FIRST", " NULLS LAST"})
    void anAsofJoinSkipsNullTimestampsWhereverTheyStand(final String nulls) {
        assertThat(rows(cdb.run("SELECT t.k, r.k FROM t ASOF JOIN (SELECT m, k FROM t ORDER BY m" + nulls
                + ") r TIMESTAMP(m) ORDER BY t.k"))).containsExactly("1|", "2|3", "3|3", "4|3");
    }

    /// `SAMPLE BY` and `LATEST ON` over rows that arrive ordered by a timestamp with NULLs take the same rows
    /// wherever those stand.
    @ParameterizedTest
    @ValueSource(strings = {"", " NULLS FIRST", " NULLS LAST", " DESC", " DESC NULLS LAST"})
    void aTimestampWithNullsGroupsTheSameInAnyOrder(final String order) {
        final String from = " FROM (SELECT m, k FROM t ORDER BY m" + order + ") TIMESTAMP(m)";
        assertThat(rows(cdb.run("SELECT m, sum(k) x" + from + " SAMPLE BY 1h ORDER BY m")))
                .containsExactly("2026-11-15T01:00:00Z|3", "2026-11-15T09:00:00Z|2");
        assertThat(rows(cdb.run("SELECT k" + from + " WHERE m IS NOT NULL LATEST ON m PARTITION BY k ORDER BY k")))
                .containsExactly("2", "3");
    }

    /// The newest buckets of a `SAMPLE BY` after an `OFFSET` are the ones the whole answer has there.
    @Test
    void anOffsetSkipsTheNewestBuckets() {
        assertThat(rows(cdb.run("SELECT ts, max(k) x FROM t SAMPLE BY 1h ORDER BY ts DESC LIMIT 2 OFFSET 1")))
                .containsExactly("2026-11-15T03:00:00Z|3", "2026-11-15T02:00:00Z|2");
        assertThat(rows(cdb.run("SELECT ts, max(k) x FROM t SAMPLE BY 1h ORDER BY ts DESC OFFSET 3")))
                .containsExactly("2026-11-15T01:00:00Z|1");
        assertThat(rows(cdb.run("SELECT ts, max(k) x FROM t SAMPLE BY 1h ORDER BY ts DESC OFFSET 0"))).hasSize(4);
        assertThat(rows(cdb.run("SELECT ts, max(k) x FROM t SAMPLE BY 1h ORDER BY ts DESC LIMIT 0 OFFSET 1")))
                .isEmpty();
    }

    /// A `LIMIT` that skips no row and one that does, in both orders of the clauses, over a sort, rows in the
    /// order they are made, a set operation and a subquery.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "LIMIT 2 OFFSET 1; 2,3", "OFFSET 1 LIMIT 2; 2,3", "OFFSET 3; 4,5", "LIMIT ALL OFFSET 3; 4,5",
        "OFFSET 3 LIMIT ALL; 4,5", "LIMIT NULL OFFSET 3; 4,5", "LIMIT ALL; 1,2,3,4,5", "LIMIT NULL; 1,2,3,4,5",
        "LIMIT NULL OFFSET NULL; 1,2,3,4,5", "LIMIT 2 OFFSET NULL; 1,2", "LIMIT 2 OFFSET 0; 1,2", "OFFSET 9; ",
        "LIMIT 0 OFFSET 1; ", "LIMIT 9223372036854775807 OFFSET 3; 4,5", "LIMIT 2 OFFSET (1); 2,3",
        "LIMIT 9223372036854775807; 1,2,3,4,5", "LIMIT 2, 4; 3,4", "LIMIT -2; 4,5"})
    void limitAndOffsetKeepTheirRows(final String clauses, final String kept) {
        final String[] expected = kept == null ? new String[0] : kept.split(",");
        for (final String query : List.of("SELECT x FROM long_sequence(5) ORDER BY x ",
                "SELECT x FROM long_sequence(5) ", "SELECT ALL x FROM long_sequence(5) ",
                "SELECT x FROM long_sequence(2) UNION ALL SELECT x + 2 FROM long_sequence(3) ORDER BY x ")) {
            assertThat(rows(cdb.run(query + clauses))).as("%s%s", query, clauses).containsExactly(expected);
            assertThat(rows(cdb.run("SELECT x FROM (" + query + clauses + ")"))).as("(%s%s)", query, clauses)
                    .containsExactly(expected);
        }
    }

    /// What `OFFSET` does not take, at the place of the number that is wrong.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "OFFSET -1; cannot skip a negative number of rows [offset=-1]; -1",
        "LIMIT 1 OFFSET -2; cannot skip a negative number of rows [offset=-2]; -2",
        "LIMIT -3 OFFSET 1; cannot use OFFSET with a LIMIT that counts from the end [limit=-3]; -3",
        "LIMIT 1, 2 OFFSET 1; cannot use OFFSET with a LIMIT of two bounds, which skips rows itself; LIMIT",
        "OFFSET 1 LIMIT 1, 2; cannot use OFFSET with a LIMIT of two bounds, which skips rows itself; LIMIT"})
    void anOffsetThatMeansNothingIsRefused(final String clauses, final String text, final String at) {
        final String sql = "SELECT x FROM long_sequence(5) ORDER BY x " + clauses;
        assertThatThrownBy(() -> cdb.run(sql)).isInstanceOfSatisfying(CdbException.class, e -> {
            assertThat(e).hasMessageStartingWith(text);
            assertThat(e.position()).isEqualTo(sql.indexOf(at));
        });
    }

    /// NULL is the largest value of every type, unless the clause says where it goes; `LIMIT` takes the first of
    /// that order, and the order of a set operation is the same.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "''; 3,2,1,4", "ASC; 3,2,1,4", "DESC; 1,4,2,3", "NULLS LAST; 3,2,1,4", "NULLS FIRST; 1,4,3,2",
        "DESC NULLS FIRST; 1,4,2,3", "DESC NULLS LAST; 2,3,1,4"})
    void nullGoesWhereTheOrderPutsIt(final String order, final String keys) {
        final String[] expected = keys.split(",");
        for (final String column : COLUMNS) {
            final String by = " ORDER BY " + column + ' ' + order;
            assertThat(rows(cdb.run("SELECT k FROM t" + by))).as(by).containsExactly(expected);
            for (int n = 1; n < expected.length; n++) {
                assertThat(rows(cdb.run("SELECT k FROM t" + by + " LIMIT " + n))).as("%s LIMIT %d", by, n)
                        .containsExactly(Stream.of(expected).limit(n).toArray(String[]::new));
            }
            assertThat(rows(cdb.run("SELECT k, " + column + " FROM t UNION SELECT k, " + column + " FROM t ORDER BY "
                    + column + ' ' + order + ", k"))).as("union%s", by)
                    .extracting(row -> row.substring(0, 1)).containsExactly(expected);
        }
    }

    /// A window orders its rows as the query does, and two windows that differ in the place of NULL alone are two.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "''; 3,2,1,4", "DESC; 1,4,2,3", "NULLS FIRST; 1,4,3,2", "DESC NULLS LAST; 2,3,1,4"})
    void aWindowPutsNullWhereItsOrderSays(final String order, final String keys) {
        for (final String column : COLUMNS) {
            for (final String partition : List.of("", "PARTITION BY k > 0 ")) {
                final String over = partition + "ORDER BY " + column;
                assertThat(rows(cdb.run("SELECT k, row_number() OVER (" + over + ' ' + order + ") r FROM t"
                        + " ORDER BY r"))).as("%s %s", over, order).extracting(row -> row.substring(0, 1))
                        .containsExactly(keys.split(","));
            }
        }
        assertThat(rows(cdb.run("SELECT row_number() OVER (ORDER BY l) a, row_number() OVER (ORDER BY l NULLS FIRST)"
                + " b, row_number() OVER (ORDER BY l DESC) c, row_number() OVER (ORDER BY l DESC NULLS LAST) e FROM t"
                + " ORDER BY k"))).containsExactly("3|1|1|3", "2|4|3|1", "1|3|4|2", "4|2|2|4");
    }

    /// A column, a table alias and an output name may be the words that are keywords in these clauses alone.
    @Test
    void theNewKeywordsAreNames() {
        assertThat(rows(cdb.run("SELECT offset, nulls, symmetric, unknown FROM names ORDER BY nulls NULLS FIRST")))
                .containsExactly("3|10|5|7", "2|20|3|6", "1|30|1|5");
        assertThat(rows(cdb.run("SELECT offset FROM names ORDER BY offset OFFSET 2"))).containsExactly("3");
        assertThat(rows(cdb.run("SELECT offset FROM names OFFSET 2"))).containsExactly("3");
        assertThat(rows(cdb.run("SELECT offset.nulls FROM names offset ORDER BY nulls LIMIT 1")))
                .containsExactly("10");
        assertThat(rows(cdb.run("SELECT x offset FROM long_sequence(2) ORDER BY offset DESC")))
                .containsExactly("2", "1");
        assertThat(rows(cdb.run("SELECT offset FROM names WHERE 2 BETWEEN symmetric AND unknown ORDER BY offset")))
                .containsExactly("1");
        assertThat(rows(cdb.run("SELECT offset FROM names WHERE 4 BETWEEN symmetric + 1 AND unknown"))).hasSize(2);
        assertThat(rows(cdb.run("SELECT count() FROM names offset TIMESTAMP(ts)"))).containsExactly("3");
    }
}
