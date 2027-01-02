package dev.marregui.cdb.internal.exec;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.plan.Plan;
import dev.marregui.cdb.internal.planner.Planner;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.Store;
import dev.marregui.cdb.internal.store.TableReader;
import dev.marregui.cdb.internal.vector.Field;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A plan that changes the store has no rows: opening it as a query is refused by what it is, and changes nothing. Its
/// EXPLAIN shows it, with the choices made for the queries inside it.
class ExecutorRefusalTest {

    private static final long NOW = 1_794_830_400_000_000L;
    private static final List<Field> QUERY_PLAN = List.of(new Field("QUERY PLAN", CdbType.VARCHAR));

    @TempDir
    private Path root;

    /// Every kind of change opened as a query is refused, naming its statement, and the table keeps its row.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "CREATE TABLE n (ts TIMESTAMP, v LONG) TIMESTAMP(ts) PARTITION BY DAY; cannot query a CREATE TABLE",
        "UPDATE t SET v = 2; cannot query an UPDATE",
        "INSERT INTO t VALUES ('2026-11-15T11:00:00.000000Z', 'b', 2); cannot query an INSERT",
        "ALTER TABLE t ADD COLUMN w LONG; cannot query an ALTER TABLE",
        "ALTER TABLE t SET TTL 5000 DAYS; cannot query an ALTER TABLE",
        "ALTER TABLE t SET COMPRESSION ON; cannot query an ALTER TABLE",
        "DROP TABLE t; cannot query a DROP, TRUNCATE or DELETE",
        "TRUNCATE TABLE t; cannot query a DROP, TRUNCATE or DELETE",
        "ALTER TABLE t DROP PARTITION LIST '2026-11-15'; cannot query a DROP, TRUNCATE or DELETE",
        "DELETE FROM t WHERE v = 1; cannot query a DROP, TRUNCATE or DELETE",
        "ALTER TABLE t DROP COLUMN v; cannot query an ALTER TABLE or a BACKUP",
        "ALTER TABLE t RENAME COLUMN v TO w; cannot query an ALTER TABLE or a BACKUP",
        "BACKUP TO '/no/such/folder'; cannot query an ALTER TABLE or a BACKUP",
        "CREATE MATERIALIZED VIEW w AS SELECT ts, sum(v) AS s FROM t SAMPLE BY 1d;"
                + " cannot query a statement on a materialized view"})
    void aChangeIsNoQuery(final String sql, final String refusal) {
        try (final Store store = Store.open(root)) {
            fill(store);
            final Plan change = plan(store, sql);
            assertThatThrownBy(() -> Executor.open(change, store, NOW))
                    .isInstanceOf(CdbException.class)
                    .hasMessage(refusal);
            assertThat(store.tables()).containsExactly("t");
            try (final TableReader reader = store.reader("t")) {
                assertThat(reader.rowCount()).isOne();
                assertThat(reader.def().columns()).hasSize(3);
            }
        }
    }

    /// An EXPLAIN of an EXPLAIN shows both, the query inside with its notes.
    @Test
    void anExplainOfAnExplainKeepsTheNotes() {
        try (final Store store = Store.open(root)) {
            fill(store);
            final Plan query = plan(store, "SELECT v FROM t");
            assertThat(Executor.explain(new Plan.Explain(query, QUERY_PLAN), store, NOW))
                    .startsWith("Explain\n")
                    .contains("reads [v], frames on the pool")
                    .contains(Executor.explain(query, store, NOW).lines().map(String::strip).toList());
        }
    }

    /// The IN subquery of an UPDATE, in a value or in its WHERE, and of a DELETE is noted as a query's is: what its
    /// scan reads. A statement without a WHERE has nothing to note.
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
        "UPDATE t SET v = 2 WHERE s IN (SELECT s FROM t WHERE v > 5)",
        "UPDATE t SET v = CASE WHEN s IN (SELECT s FROM t WHERE v > 5) THEN 1 ELSE 2 END",
        "DELETE FROM t WHERE s IN (SELECT s FROM t WHERE v > 5)"})
    void theSubqueriesOfAChangeAreNoted(final String sql) {
        try (final Store store = Store.open(root)) {
            fill(store);
            assertThat(Executor.explain(plan(store, sql), store, NOW)).contains("reads [s], selects on [v]");
            assertThat(Executor.explain(new Plan.Delete("t", null), store, NOW)).doesNotContain("reads");
        }
    }

    private static void fill(final Store store) {
        execute(store, "CREATE TABLE t (ts TIMESTAMP, s SYMBOL, v LONG) TIMESTAMP(ts) PARTITION BY DAY");
        execute(store, "INSERT INTO t VALUES ('2026-11-15T10:00:00.000000Z', 'a', 1)");
    }

    private static void execute(final Store store, final String sql) {
        Executor.execute((Plan.Change) plan(store, sql), store, NOW);
    }

    private static Plan plan(final Store store, final String sql) {
        return Planner.plan(Parser.parse(sql), store::def, NOW);
    }
}
