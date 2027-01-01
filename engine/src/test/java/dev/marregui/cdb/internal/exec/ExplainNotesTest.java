package dev.marregui.cdb.internal.exec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbOptions;
import dev.marregui.cdb.internal.exec.ViewRefreshTest.Db;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;

import static dev.marregui.cdb.internal.exec.ViewRefreshTest.HOURLY;
import static org.assertj.core.api.Assertions.assertThat;

/// What `EXPLAIN` says beside a node of how it runs: a query used twice, a file, and a drop that cannot be undone.
class ExplainNotesTest {

    @TempDir
    private Path root;

    /// A query that the statement uses twice says at each use that it is run once.
    @Test
    void aQueryUsedTwiceIsRunOnce() {
        try (final Db db = new Db(root)) {
            db.createBase();
            final String twice = "WITH q AS (SELECT k, sum(v) AS n FROM t GROUP BY k)"
                    + " SELECT a.k, b.n FROM q a JOIN q b ON a.k = b.k";
            assertThat(explain(db.store, twice)).containsPattern("(?s)run once.*run once");
            assertThat(db.query(twice)).isEqualTo(db.query("SELECT k, sum(v) AS n FROM t GROUP BY k")).hasSize(2);
        }
    }

    /// A file is read for the columns the query names, and by one thread when it is a CSV.
    @Test
    void aFileNamesTheColumnsRead() throws IOException {
        final Path files = Files.createDirectory(root.resolve("files"));
        Files.writeString(files.resolve("n.csv"), "a,b,c\n1,2,3\n");
        try (final Store store = Store.open(root.resolve("root"), new CdbOptions(0L, 0L, files))) {
            assertThat(explain(store, "SELECT c FROM read_csv('n.csv') WHERE a <> ''"))
                    .contains("reads [a, c], serial");
        }
    }

    /// A drop of a view's partition names the buckets that cannot be computed again, and only then.
    @Test
    void aDropNamesWhatIsLostForGood() {
        try (final Db db = new Db(root)) {
            db.createBase();
            db.run("CREATE MATERIALIZED VIEW w PARTITION BY DAY AS " + HOURLY);
            db.run("REFRESH MATERIALIZED VIEW w");
            final String drop = "ALTER TABLE w DROP PARTITION LIST '2026-11-10'";
            assertThat(explain(db.store, drop)).doesNotContain("loses for good");
            db.run("ALTER TABLE t DROP PARTITION LIST '2026-11-10'");
            assertThat(explain(db.store, drop))
                    .contains("loses for good the buckets whose input rows are gone [ranges=2026-11-10T00:00:00Z..");
        }
    }

    private static String explain(final Store store, final String sql) {
        final Plan plan = Planner.plan(Parser.parse(sql), store.plannedDefs(), Db.NOW_MICROS);
        return Executor.explain(plan, store, Db.NOW_MICROS);
    }
}
