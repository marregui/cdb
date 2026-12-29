package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.schema.TimeSpans;
import dev.marregui.cdb.internal.vector.Cursor;

import static org.assertj.core.api.Assertions.assertThat;

/// `EXPLAIN` of a read of a materialised view, its node noted with how many pieces are stored and how many computed as
/// the view stands: nothing is opened, and the note follows the time the query asks for. The view's state is set here
/// by marks alone, as its rows are never read.
class ViewReadPlanTest {

    private static final long NOW = Times.parse("2026-11-14T12:00:00", 0);

    private static final String ONE_HOUR = "INSERT INTO trades VALUES ('2026-11-01T10:20:00Z', 1)";

    @TempDir
    private Path root;

    private Store store;

    @BeforeEach
    void createTheView() {
        store = Store.open(root);
        run("CREATE TABLE trades (ts TIMESTAMP, qty LONG) TIMESTAMP(ts) PARTITION BY DAY");
        create("v", "AS SELECT ts, sum(qty) AS total FROM trades SAMPLE BY 1h");
    }

    @AfterEach
    void close() {
        store.close();
    }

    /// The whole of a view never filled is computed.
    @Test
    void aViewNeverFilledIsOneComputedPiece() {
        assertThat(explain("SELECT * FROM v")).isEqualTo("""
                ViewScan v ts=$0 -- pieces: 0 stored, 1 computed
                  Input trades EXACT bucket=1h before=0us after=0us
                  Scan v [0, 1] [-inf, +inf) -- reads [ts, total], frames on the pool
                  SampleBy 1h ts=$0 keys=[] aggs=[total:LONG=sum($1)] -- parallel over frames
                    Scan trades [0, 1] [-inf, +inf) -- reads [ts, qty], frames on the pool
                """);
    }

    /// A clean view is one stored piece, a change in it cuts it in three, and a condition on time counts only what it
    /// takes.
    @Test
    void thePiecesFollowTheChangesAndTheTimeAsked() {
        clean("v");
        assertThat(pieces("SELECT * FROM v")).isEqualTo("1 stored, 0 computed");
        run(ONE_HOUR);
        assertThat(pieces("SELECT * FROM v")).isEqualTo("2 stored, 1 computed");
        assertThat(pieces("SELECT * FROM v WHERE ts < '2026-11-01T10:00:00Z'")).isEqualTo("1 stored, 0 computed");
        assertThat(pieces("SELECT * FROM v WHERE ts = '2026-11-01T10:00:00Z'")).isEqualTo("0 stored, 1 computed");
        assertThat(pieces("SELECT * FROM v WHERE ts >= '2026-11-01T10:00:00Z'")).isEqualTo("1 stored, 1 computed");
        run("INSERT INTO trades VALUES ('2026-11-01T14:20:00Z', 1)");
        assertThat(pieces("SELECT * FROM v")).isEqualTo("3 stored, 2 computed");
    }

    /// An hour whose rows were dropped from the table is never computed.
    @Test
    void droppedRowsAreNotComputed() {
        run(ONE_HOUR);
        run("INSERT INTO trades VALUES ('2026-11-02T10:20:00Z', 1)");
        clean("v");
        run("ALTER TABLE trades DROP PARTITION LIST '2026-11-01'");
        assertThat(pieces("SELECT * FROM v")).isEqualTo("1 stored, 0 computed");
    }

    /// Any change computes the whole of a view whose query cannot be cut.
    @Test
    void aFullViewIsComputedWhole() {
        create("newest", "FULL REFRESH AS SELECT * FROM trades LIMIT 5");
        clean("newest");
        assertThat(pieces("SELECT * FROM newest")).isEqualTo("1 stored, 0 computed");
        run(ONE_HOUR);
        assertThat(pieces("SELECT * FROM newest")).isEqualTo("0 stored, 1 computed");
    }

    /// The rows of a view are in time order however many pieces they come in: an ASOF join takes them on either side as
    /// they are.
    @Test
    void anAsofJoinTakesAViewOnEitherSide() {
        clean("v");
        run(ONE_HOUR);
        for (final String sql : List.of("SELECT t.ts, v.total FROM trades t ASOF JOIN v",
                "SELECT v.ts, t.qty FROM v ASOF JOIN trades t")) {
            assertThat(explain(sql)).contains("2 stored, 1 computed").doesNotContain("Sort");
            try (final Cursor rows = Executor.open(plan(sql), store, NOW)) {
                assertThat(rows.next().size).isOne();
            }
        }
    }

    private void clean(final String view) {
        store.views().cleared(view, TimeSpans.ALL, Map.of("trades", TimeSpans.ALL), store.views().begin(view));
    }

    private void create(final String view, final String definition) {
        store.create(((Plan.CreateView) plan("CREATE MATERIALIZED VIEW " + view + ' ' + definition)).def(), false);
    }

    private String explain(final String sql) {
        return Executor.explain(plan(sql), store, NOW);
    }

    private String pieces(final String sql) {
        return explain(sql).lines().filter(line -> line.contains("ViewScan ")).findFirst().orElseThrow()
                .replaceFirst(".* -- pieces: ", "");
    }

    private Plan plan(final String sql) {
        return Planner.planned(Parser.parse(sql), store::def, NOW).plan();
    }

    private void run(final String sql) {
        Executor.execute((Plan.Change) plan(sql), store, NOW);
    }
}
