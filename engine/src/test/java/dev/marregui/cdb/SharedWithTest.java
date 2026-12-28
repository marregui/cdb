package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import dev.marregui.cdb.internal.vector.QueryMemory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A query of a WITH read more than once answers what the same statement answers with that query written out at each
/// use, which runs it each time: with room for its rows, and with none. EXPLAIN tells which queries are shared.
class SharedWithTest {

    /// Rows over several frames of 65,536 and three days.
    private static final int ROWS = 200_000;
    /// The rows the queries themselves hold fit in what a query has free; no page is kept.
    private static final long NO_ROOM_BYTES = 1L;
    private static final long ROOM_BYTES = 512L << 20;
    private static final String JOINED = "SELECT l.ts ts, l.k k, l.v v, r.name name FROM l ASOF JOIN r ON k";

    @TempDir
    private static Path root;
    private static Cdb cdb;

    @BeforeAll
    static void fill() {
        cdb = Cdb.open(root);
        cdb.run("CREATE TABLE l (ts TIMESTAMP, k LONG, v DOUBLE) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO l SELECT timestamp_sequence('2026-01-01', 1200000), x % 24, CASE WHEN x % 97 = 0 THEN NULL"
                + " ELSE (x * 7919 % 1000) / 8.0 END FROM long_sequence(" + ROWS + ")");
        cdb.run("CREATE TABLE r (ts TIMESTAMP, k LONG, name SYMBOL) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("INSERT INTO r SELECT timestamp_sequence('2025-12-31', 600000000), x % 24, 'v' || x % 5"
                + " FROM long_sequence(500)");
    }

    @AfterAll
    static void close() {
        cdb.close();
    }

    /// Each statement's query, and the statement, `@` where it reads the query: `@ a` is one use named `a`.
    static List<List<String>> statements() {
        final String totals = "SELECT k, count() n, sum(v) s FROM l GROUP BY k";
        final String minutes = "SELECT ts, count() n, max(v) m FROM l SAMPLE BY 1m ORDER BY ts";
        return List.of(
                // the frames of a join, read by an aggregate and by a join whose rows are aggregated
                List.of(JOINED, "SELECT count() n, sum(a.v) s, max(c.m) m FROM @ a JOIN (SELECT k, max(v) m FROM @ b"
                        + " WHERE v > 3 GROUP BY k) c ON a.k = c.k"),
                // by three aggregates
                List.of(JOINED, "SELECT count() n, 'a' u FROM @ a UNION ALL SELECT count(), 'b' FROM @ b WHERE v > 90"
                        + " UNION ALL SELECT count(), name FROM @ c WHERE name = 'v3' GROUP BY name"),
                // by a sort that streams the pages, then by an aggregate
                List.of(JOINED, "SELECT x.ts, x.k, x.v, x.name FROM (SELECT * FROM @ a ORDER BY v DESC, ts LIMIT 50) x"
                        + " JOIN (SELECT k, count() n FROM @ b GROUP BY k) y ON x.k = y.k ORDER BY x.v DESC, x.ts"),
                // by a limit that stops early, on either side
                List.of(JOINED, "SELECT count() n FROM (SELECT * FROM @ a LIMIT 10) x JOIN @ b ON x.ts = b.ts"),
                List.of(JOINED, "SELECT count() n FROM @ a JOIN (SELECT * FROM @ b LIMIT 10) x ON x.ts = a.ts"),
                // rows that come one page after the other
                List.of(totals, "SELECT a.k, a.n, b.s FROM @ a JOIN @ b ON a.k = b.k ORDER BY a.k"),
                List.of(totals, "SELECT a.k, a.s - b.s d FROM @ a CROSS JOIN @ b ORDER BY a.k, b.k"),
                List.of(minutes, "SELECT a.ts, a.n, b.m FROM @ a ASOF JOIN @ b ORDER BY a.ts"),
                List.of(minutes, "SELECT * FROM @ a EXCEPT SELECT * FROM @ b WHERE n > 49"),
                List.of("SELECT DISTINCT k FROM l", "SELECT a.k FROM @ a JOIN @ b ON a.k = b.k ORDER BY a.k"),
                List.of("SELECT k, v, row_number() OVER (PARTITION BY k ORDER BY ts) n FROM l",
                        "SELECT count() c FROM @ a JOIN (SELECT k, max(n) n FROM @ b GROUP BY k) x"
                                + " ON a.k = x.k WHERE a.n = x.n"),
                // a side that is never read, as the other is empty
                List.of(JOINED, "SELECT count() n FROM @ a JOIN (SELECT * FROM @ b WHERE v > 1e9) x ON x.k = a.k"),
                // no row at all
                List.of("SELECT k, count() n FROM l WHERE k > 99 GROUP BY k", "SELECT * FROM @ a UNION ALL"
                        + " SELECT * FROM @ b"),
                // a subquery inside the shared query, and the query inside a subquery
                List.of("SELECT k, sum(v) s FROM l WHERE k IN (SELECT k FROM r WHERE name = 'v1') GROUP BY k",
                        "SELECT a.k, a.s, b.s t FROM @ a JOIN @ b ON a.k = b.k ORDER BY a.k"),
                List.of(totals, "SELECT count() n FROM l WHERE k IN (SELECT a.k FROM @ a JOIN @ b ON a.k = b.k"
                        + " WHERE a.n > 8333)"));
    }

    /// Every use inside one statement, with room for the rows and without, on a budget that ends where it began.
    @ParameterizedTest
    @MethodSource("statements")
    void answersAsIfWrittenOut(final List<String> query) {
        final String sql = "WITH q AS (" + query.getFirst() + ") " + query.getLast().replace("@", "q");
        final List<List<String>> expected = rows(cdb.run(query.getLast().replace("@", "(" + query.getFirst() + ")")));
        assertThat(cdb.explain(sql)).contains("Shared q");
        for (final long bytes : new long[] {ROOM_BYTES, NO_ROOM_BYTES}) {
            final QueryMemory.Budget budget = new QueryMemory.Budget(bytes);
            // twice: what one run keeps must not reach the next
            for (int run = 0; run < 2; run++) {
                List<List<String>> found = null;
                try {
                    found = rows(QueryMemory.scoped(budget, () -> cdb.run(sql)));
                } catch (final CdbException e) {
                    // the query's own rows may pass a budget of nothing, shared or not
                    assertThat(bytes == NO_ROOM_BYTES && e.isOverMemory()).as(e.toString()).isTrue();
                }
                if (found != null) {
                    assertThat(found).as("%s in %d bytes", sql, bytes).isEqualTo(expected);
                }
                assertThat(budget.usedBytes()).isZero();
            }
        }
    }

    /// A query two others read is run once for both, and one of them read twice once too.
    @Test
    void aQueryOfAQueryIsShared() {
        final String sql = "WITH a AS (" + JOINED + "), b AS (SELECT k, sum(v) s FROM a GROUP BY k),"
                + " c AS (SELECT k, max(v) m FROM a GROUP BY k)"
                + " SELECT b.k, b.s, c.m, d.s FROM b JOIN c ON b.k = c.k JOIN b d ON b.k = d.k ORDER BY b.k";
        final String a = "(" + JOINED + ")";
        final String b = "(SELECT k, sum(v) s FROM " + a + " GROUP BY k)";
        final String written = "SELECT b.k, b.s, c.m, d.s FROM " + b + " b JOIN (SELECT k, max(v) m FROM " + a
                + " GROUP BY k) c ON b.k = c.k JOIN " + b + " d ON b.k = d.k ORDER BY b.k";
        assertThat(cdb.explain(sql)).contains("Shared a", "Shared b").doesNotContain("Shared c");
        assertThat(rows(cdb.run(sql))).isEqualTo(rows(cdb.run(written)));
    }

    /// A query read once, a plain scan, a generator, and a use whose own time range went into the query stay as they
    /// were.
    @Test
    void whatIsNotShared() {
        for (final String sql : List.of(
                "WITH q AS (" + JOINED + ") SELECT count() FROM q",
                "WITH q AS (SELECT ts, k, v * 2 w FROM l WHERE v > 3) SELECT count() FROM q a JOIN q b ON a.ts = b.ts",
                "WITH q AS (SELECT k, sum(rnd_double()) s FROM l GROUP BY k) SELECT a.s - b.s FROM q a JOIN q b"
                        + " ON a.k = b.k",
                "WITH q AS (SELECT * FROM l ASOF JOIN r ON k) SELECT count() FROM q WHERE ts < '2026-01-02'"
                        + " UNION ALL SELECT count() FROM q")) {
            assertThat(cdb.explain(sql)).as(sql).doesNotContain("Shared");
        }
    }

    /// An INSERT reads a shared query as a SELECT does.
    @Test
    void anInsertReadsASharedQuery() {
        cdb.run("CREATE TABLE sink (ts TIMESTAMP, n LONG, m DOUBLE) TIMESTAMP(ts) PARTITION BY DAY");
        final String sql = "WITH q AS (SELECT ts, count() n, max(v) m FROM l SAMPLE BY 1h)"
                + " SELECT a.ts, a.n, b.m FROM q a JOIN q b ON a.ts = b.ts";
        assertThat(cdb.explain("INSERT INTO sink " + sql)).contains("Shared q");
        assertThat(cdb.run("INSERT INTO sink " + sql).updateCount()).isEqualTo(cdb.run(sql).rowCount());
        assertThat(rows(cdb.run("SELECT * FROM sink"))).isEqualTo(rows(cdb.run(sql + " ORDER BY a.ts")));
    }

    /// A statement that fails, or is cancelled, while the uses read leaves nothing counted, and the next one answers.
    @Test
    void aStatementThatStopsHoldsNothing() {
        final QueryMemory.Budget budget = new QueryMemory.Budget(ROOM_BYTES);
        final String uses = ") SELECT a.ts, a.v, b.name FROM q a JOIN q b ON a.ts = b.ts";
        final String fails = "WITH q AS (SELECT ts, k, v, name FROM (" + JOINED + ") WHERE substring(name, 1,"
                + " CASE WHEN ts > '2026-01-02' THEN -1 ELSE 1 END) = 'v'" + uses;
        assertThat(cdb.explain(fails)).contains("Shared q");
        assertThatThrownBy(() -> QueryMemory.scoped(budget, () -> cdb.run(fails))).isInstanceOf(CdbException.class);
        assertThat(budget.usedBytes()).isZero();
        final String sql = "WITH q AS (" + JOINED + uses;
        final CdbCancel cancel = new CdbCancel();
        // cancelled by the first batch, while the kept rows are read
        assertThatThrownBy(() -> QueryMemory.scoped(budget, () -> {
            cdb.stream(sql, 0L, 0, cancel, _ -> cancel.cancel());
            return null;
        })).isInstanceOf(CdbException.class);
        assertThat(budget.usedBytes()).isZero();
        assertThat(QueryMemory.scoped(budget, () -> cdb.run(sql)).rowCount()).isEqualTo(ROWS);
        assertThat(budget.usedBytes()).isZero();
    }

    /// Each use still counts its columns, so a chain of queries that doubles them is refused, not planned for ever.
    @Test
    void aChainThatDoublesItsColumnsIsRefused() {
        final StringBuilder sql = new StringBuilder("WITH q0 AS (SELECT k FROM l)");
        for (int i = 1; i <= 40; i++) {
            sql.append(", q").append(i).append(" AS (SELECT a.k FROM q").append(i - 1).append(" a JOIN q")
                    .append(i - 1).append(" b ON a.k = b.k)");
        }
        assertThatThrownBy(() -> cdb.run(sql + " SELECT count() FROM q40")).isInstanceOf(CdbException.class)
                .hasMessageStartingWith("refuse statement over the column limit");
    }

    private static List<List<String>> rows(final CdbResult result) {
        final List<List<String>> out = new ArrayList<>();
        for (int r = 0; r < result.rowCount(); r++) {
            final List<String> row = new ArrayList<>();
            for (int c = 0; c < result.columnCount(); c++) {
                row.add(result.isNull(r, c) ? null : switch (result.type(c)) {
                    case LONG, TIMESTAMP -> Long.toString(result.getLong(r, c));
                    case DOUBLE -> Double.toString(result.getDouble(r, c));
                    case SYMBOL, VARCHAR -> result.getText(r, c);
                    case final CdbType other -> throw new AssertionError("no value of the test's [type=" + other + ']');
                });
            }
            out.add(row);
        }
        return out;
    }
}
