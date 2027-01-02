package dev.marregui.cdb.internal.planner;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.internal.exec.Executor;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.vector.Cursor;
import dev.marregui.cdb.internal.vector.Page;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A WHERE term over a join fails, or not, on the joined rows, wherever the planner places it. A term that can fail
/// on a row (text read as a timestamp, a negative substring length) must not start failing on a row the join drops,
/// nor stop failing on a joined row another term drops. The tables here are the fixture of
/// [JoinPushdownOnErrorTest] too.
class JoinPushdownErrorTest {

    private static final long NOW = Times.parse("2026-12-15T12:00:00", 0);

    @TempDir
    private Path root;

    /// A right row with bad text and no match on the left: the join drops it, so the query answers no row.
    @Test
    void rightTermDoesNotFailOnAnUnmatchedRightRow() {
        try (final Store store = store(root)) {
            assertThat(count(store, "SELECT * FROM e1 JOIN e2 ON ek = fk WHERE fv > fts")).isZero();
            assertThat(count(store, "SELECT * FROM e1 JOIN e2 ON ek = fk WHERE substring(fv, 1, fx) = 'g'")).isZero();
        }
    }

    /// A left row with bad text and no match on the right: the inner join drops it, so the query answers no row.
    @Test
    void leftTermDoesNotFailOnAnUnmatchedLeftRow() {
        try (final Store store = store(root)) {
            assertThat(count(store, "SELECT * FROM e2 JOIN e1 ON fk = ek WHERE fv > fts")).isZero();
        }
    }

    /// The bad row is a joined row, and the term that reads both sides fails it, unless a term before it drops it.
    @Test
    void crossSideTermStillFailsOnAJoinedRow() {
        try (final Store store = store(root)) {
            assertThatThrownBy(() -> count(store, "SELECT * FROM e2 CROSS JOIN e1 WHERE fx < 1 AND fv > ets"))
                    .isInstanceOf(CdbException.class);
            assertThat(count(store, "SELECT * FROM e2 CROSS JOIN e1 WHERE fx > 0 AND fv > ets")).isZero();
        }
    }

    // e1 holds one row; e2 one row that joins it on the symbol and one, 'garbage' with fx = -1, that joins nothing
    static Store store(final Path root) {
        final Store store = Store.open(root);
        run(store, "CREATE TABLE e1 (ets TIMESTAMP, ek SYMBOL, ev VARCHAR) TIMESTAMP(ets) PARTITION BY HOUR");
        run(store, "CREATE TABLE e2 (fts TIMESTAMP, fk SYMBOL, fv VARCHAR, fx LONG) TIMESTAMP(fts) PARTITION BY HOUR");
        run(store, "INSERT INTO e1 VALUES ('2026-12-15T01:00:00Z', 'x', '2026-01-01')");
        run(store, "INSERT INTO e2 VALUES ('2026-12-15T01:00:00Z', 'x', '2026-02-01', 1),"
                + " ('2026-12-15T02:00:00Z', 'w', 'garbage', -1)");
        return store;
    }

    static int count(final Store store, final String sql) {
        int rows = 0;
        try (final Cursor cursor = Executor.open(Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW)) {
            Page page;
            while ((page = cursor.next()) != null) {
                rows += page.size;
            }
        }
        return rows;
    }

    private static void run(final Store store, final String sql) {
        Executor.execute((Plan.Change) Planner.plan(Parser.parse(sql), store::def, NOW), store, NOW);
    }
}
