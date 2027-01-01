package dev.marregui.cdb;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// `Cdb.explain(sql)`: the plan tree, one node per line, each with the executor's choices after ` -- `: the columns
/// a scan reads once unused ones are pruned and the ones its pre-filter terms select on, whether an operator runs per
/// frame on the query pool or serially, a sort that reads its other columns late, and a join's build side. The
/// statement is planned, never run.
class CdbExplainTest {

    @TempDir
    private Path root;

    /// A cdb over `root` with `t` (one row) and `u` (empty).
    private Cdb open() {
        final Cdb cdb = Cdb.open(root);
        try {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, s SYMBOL, v LONG, d DOUBLE, x VARCHAR) TIMESTAMP(ts)"
                    + " PARTITION BY DAY");
            cdb.run("CREATE TABLE u (ts TIMESTAMP, s SYMBOL, w LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO t VALUES ('2026-11-15T10:00:00.000000Z', 'a', 1, 1.5, 'q')");
            return cdb;
        } catch (final RuntimeException e) {
            cdb.close();
            throw e;
        }
    }

    /// A scan reads only the columns above it use; a text term selects on its column in the partition, and the
    /// projection over the scan runs per frame.
    @Test
    void aScanReadsOnlyWhatIsUsed() {
        try (final Cdb cdb = open()) {
            assertThat(cdb.explain("SELECT v FROM t WHERE s = 'a'")).isEqualTo(
                    "Project [v:LONG=$2] -- per frame on the pool\n"
                            + "  Scan t [0, 1, 2, 3, 4] [-inf, +inf) terms [$1 = 'a'] -- reads [v], selects on [s],"
                            + " frames on the pool\n");
        }
    }

    /// A statement that is an `EXPLAIN` already is explained as the statement in it.
    @Test
    void anExplainIsExplainedOnce() {
        try (final Cdb cdb = open()) {
            assertThat(cdb.explain("EXPLAIN SELECT v FROM t")).isEqualTo(cdb.explain("SELECT v FROM t"))
                    .contains("Scan t");
        }
    }

    /// A term on a UUID column shows the whole value, that of the smallest high half too.
    @Test
    void aUuidTermIsTheValue() {
        try (final Cdb cdb = open()) {
            cdb.run("CREATE TABLE k (id UUID)");
            for (final String id : List.of("11111111-2222-3333-4444-555555555555",
                    "80000000-0000-0000-0000-000000000001")) {
                assertThat(cdb.explain("SELECT id FROM k WHERE id = '" + id + "'"))
                        .contains("terms [$0 = '" + id + "']");
            }
        }
    }

    /// A grouped aggregate over a scan runs per frame; one over a random generator's projection runs serially, so the
    /// generator's values keep their serial order.
    @Test
    void parallelOrSerial() {
        try (final Cdb cdb = open()) {
            assertThat(cdb.explain("SELECT s, sum(v) FROM t")).isEqualTo("""
                    Aggregate keys=[s:SYMBOL=$1] aggs=[sum(v):LONG=sum($2)] -- parallel over frames
                      Scan t [0, 1, 2, 3, 4] [-inf, +inf) -- reads [s, v], frames on the pool
                    """);
            assertThat(cdb.explain("SELECT v, rnd_double() FROM t")).isEqualTo("""
                    Project [v:LONG=$2, rnd_double():DOUBLE=rnd_double()] -- serial
                      Scan t [0, 1, 2, 3, 4] [-inf, +inf) -- reads [v], frames on the pool
                    """);
        }
    }

    /// A sort with a limit over every column reads its key column first and the others for the kept rows only.
    @Test
    void aSortReadsLate() {
        try (final Cdb cdb = open()) {
            assertThat(cdb.explain("SELECT * FROM t ORDER BY v LIMIT 3").lines()).element(1).isEqualTo(
                    "  Sort [$2] -- parallel over frames, read late: the columns the keys and the filter do not"
                            + " need are read for the kept rows only");
        }
    }

    /// A join reads its right side whole first and streams its left side.
    @Test
    void aJoinBuildsItsRightSide() {
        try (final Cdb cdb = open()) {
            assertThat(cdb.explain("SELECT t.v, u.w FROM t JOIN u ON t.s = u.s").lines()).element(1).isEqualTo(
                    "  Join inner on =($1, $6) -- parallel over frames, by hash, build side right: read whole first,"
                            + " the left streams");
        }
    }

    /// A join says how it finds its pairs: by hash for one `=` between an expression of each side, by testing every
    /// pair for any other condition, and nothing for a cross join, which has none.
    @Test
    void aJoinSaysHowItFindsItsPairs() {
        try (final Cdb cdb = open()) {
            for (final String on : List.of("t.v = u.w", "t.v + 1 = u.w", "round(t.d, 0) = round(u.w * 0.5, 0)",
                    "dateadd('m', 5, u.ts) = t.ts", "lower(t.x) = u.s")) {
                assertThat(join(cdb, "JOIN u ON " + on)).as(on).contains(", by hash, build side right");
            }
            for (final String on : List.of("t.v < u.w", "t.v = 1", "t.v + u.w = 3", "t.v = u.w AND t.s = u.s",
                    "t.v = t.d", "t.v = t.v + u.w", "t.d = u.w", "substring(t.x, 1, t.v) = u.s")) {
                assertThat(join(cdb, "JOIN u ON " + on)).as(on).contains(", every pair tested, build side right");
            }
            assertThat(join(cdb, "CROSS JOIN u")).contains("frames, build side right");
        }
    }

    /// Explaining a change plans it and leaves the table as it was; the change itself carries no note.
    @Test
    void explainingAChangeDoesNotRunIt() {
        try (final Cdb cdb = open()) {
            assertThat(cdb.explain("UPDATE t SET v = 2")).isEqualTo("Update t set $2=2\n");
            assertThat(cdb.explain("INSERT INTO u SELECT ts, s, v FROM t").lines()).first()
                    .isEqualTo("Insert u [0, 1, 2]");
            final CdbResult result = cdb.run("SELECT v FROM t");
            assertThat(result.rowCount()).isEqualTo(1);
            assertThat(result.getLong(0, 0)).isEqualTo(1);
            assertThat(cdb.run("SELECT count() FROM u").getLong(0, 0)).isZero();
        }
    }

    /// A key that can fail is tested pair by pair, so a join with an empty side never computes it: an instant no
    /// TIMESTAMP_NS can hold, which a `case` or a `coalesce` would convert, ends no query that has nothing to pair.
    @Test
    void aKeyThatCanFailIsNotComputedForAnEmptySide() {
        try (final Cdb cdb = open()) {
            cdb.run("CREATE TABLE far (k LONG, t TIMESTAMP, n TIMESTAMP_NS)");
            cdb.run("CREATE TABLE none (k LONG, t TIMESTAMP, n TIMESTAMP_NS)");
            cdb.run("INSERT INTO far VALUES (1, '3000-01-01T00:00:00.000000Z', NULL)");
            for (final String key : List.of("coalesce(a.n, a.t)", "CASE WHEN a.k > 0 THEN a.t ELSE a.n END")) {
                assertThat(count(cdb, "far a LEFT JOIN none b ON " + key + " = b.n")).as(key).isEqualTo(1);
                assertThat(count(cdb, "none b JOIN far a ON b.n = " + key)).as(key).isZero();
                assertThat(count(cdb, "none b LEFT JOIN far a ON b.n = " + key)).as(key).isZero();
            }
        }
    }

    private static long count(final Cdb cdb, final String from) {
        return cdb.run("SELECT count() FROM " + from).getLong(0, 0);
    }

    private static String join(final Cdb cdb, final String join) {
        return cdb.explain("SELECT t.v, u.w FROM t " + join).lines().toList().get(1);
    }
}
