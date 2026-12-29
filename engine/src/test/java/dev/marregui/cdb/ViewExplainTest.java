package dev.marregui.cdb;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

/// `EXPLAIN CREATE MATERIALIZED VIEW`: under the statement, one line per input with its mapping, the bucket and how
/// far before and after its own time a changed row reaches. The statement is planned, never run.
class ViewExplainTest {

    @TempDir
    private Path root;

    /// A cdb over `root` with two empty tables, `trades` and `quotes`.
    private Cdb open() {
        final Cdb cdb = Cdb.open(root);
        try {
            cdb.run("CREATE TABLE trades (ts TIMESTAMP, sym SYMBOL, qty LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("CREATE TABLE quotes (ts TIMESTAMP, sym SYMBOL, price DOUBLE) TIMESTAMP(ts) PARTITION BY DAY");
            return cdb;
        } catch (final RuntimeException e) {
            cdb.close();
            throw e;
        }
    }

    /// A drop of a view's partition names the buckets no refresh can compute again, and only those.
    @Test
    void aDropNamesWhatIsLostForGood() {
        try (final Cdb cdb = open()) {
            cdb.run("INSERT INTO trades VALUES ('2026-11-10T01:00:00Z', 'a', 1), ('2026-11-12T01:00:00Z', 'a', 2)");
            cdb.run("CREATE MATERIALIZED VIEW hourly PARTITION BY DAY AS SELECT ts, sum(qty) AS q FROM trades"
                    + " SAMPLE BY 1h");
            cdb.run("REFRESH MATERIALIZED VIEW hourly");
            cdb.run("ALTER TABLE trades DROP PARTITION LIST '2026-11-10'");

            assertThat(cdb.explain("ALTER TABLE hourly DROP PARTITION LIST '2026-11-10'"))
                    .contains("loses for good the buckets whose input rows are gone [ranges=2026-11-10T01:00:00Z..");
            assertThat(cdb.explain("ALTER TABLE hourly DROP PARTITION LIST '2026-11-12'"))
                    .doesNotContain("loses for good");
        }
    }

    /// One table by the hour is exact, and the view is not created.
    @Test
    void aSampleByIsExact() {
        try (final Cdb cdb = open()) {
            for (int i = 0; i < 2; i++) {
                assertThat(cdb.explain("CREATE MATERIALIZED VIEW hourly AS SELECT ts, sum(qty) AS q FROM trades"
                        + " SAMPLE BY 1h").lines()).element(1)
                        .isEqualTo("  Input trades EXACT bucket=1h before=0us after=0us");
            }
        }
    }

    /// An ASOF join shows its tolerance on the right side only.
    @Test
    void anAsOfJoinShowsItsTolerance() {
        try (final Cdb cdb = open()) {
            assertThat(cdb.explain("CREATE MATERIALIZED VIEW minutes AS SELECT timestamp_floor('1m', t.ts) AS minute,"
                    + " avg(q.price) AS p FROM trades t ASOF JOIN quotes q ON (sym) TOLERANCE 10s GROUP BY minute")
                    .lines().filter(l -> l.contains("Input "))).containsExactly(
                    "  Input trades BOUNDED bucket=1m before=0us after=0us",
                    "  Input quotes BOUNDED bucket=1m before=0us after=10000000us");
        }
    }

    /// A query whose changes cannot be followed shows that each of them recomputes the view.
    @Test
    void aFullRefreshSaysSo() {
        try (final Cdb cdb = open()) {
            assertThat(cdb.explain("CREATE MATERIALIZED VIEW newest FULL REFRESH AS SELECT * FROM trades"
                    + " LATEST ON ts PARTITION BY sym").lines()).element(1)
                    .isEqualTo("  Input trades FULL bucket=none before=0us after=0us");
        }
    }
}
