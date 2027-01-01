package dev.marregui.cdb.internal.entry;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;

import static org.assertj.core.api.Assertions.assertThat;

/// The kind of every statement cdb has, which says who may run it and for how long.
class StatementKindTest {

    private static final Map<StatementKind, List<String>> STATEMENTS = Map.of(
            StatementKind.READ, List.of("SELECT 1", "WITH a AS (SELECT 1 x) SELECT x FROM a", "SHOW TABLES",
                    "EXPLAIN SELECT 1", "EXPLAIN DROP TABLE t"),
            StatementKind.CREATE_TABLE, List.of("CREATE TABLE t (ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY"),
            StatementKind.BACKUP, List.of("BACKUP TO '/b'"),
            StatementKind.CHANGE, List.of("INSERT INTO t VALUES (1)", "UPDATE t SET n = 1", "DELETE FROM t",
                    "TRUNCATE TABLE t", "DROP TABLE t", "ALTER TABLE t ADD COLUMN n LONG",
                    "ALTER TABLE t SET COMPRESSION ON", "ALTER TABLE t DROP PARTITION LIST '2026-11-18'",
                    "ALTER TABLE t DROP COLUMN n", "ALTER TABLE t RENAME COLUMN n TO m",
                    "ALTER TABLE t ALTER COLUMN j DROP SCHEMA",
                    "CREATE MATERIALIZED VIEW v AS SELECT ts, max(n) FROM t SAMPLE BY 1h",
                    "DROP MATERIALIZED VIEW v", "ALTER MATERIALIZED VIEW v SET REFRESH EVERY 1h",
                    "REFRESH MATERIALIZED VIEW v FULL"));

    /// Each statement has the kind it is listed under, and every form of statement is listed.
    @Test
    void everyStatementHasItsKind() {
        final Set<Class<?>> seen = new HashSet<>();
        STATEMENTS.forEach((kind, statements) -> statements.forEach(sql -> {
            assertThat(StatementKind.of(sql)).as(sql).isEqualTo(kind);
            seen.add(Parser.parse(sql).getClass());
        }));

        assertThat(seen).containsExactlyInAnyOrder(forms(Ast.Statement.class).toArray(Class<?>[]::new));
    }

    /// Text that is no statement has the kind that runs nothing.
    @Test
    void otherTextIsInvalid() {
        for (final String sql : List.of("", "SELEC 1", "DROP", "SELECT 1 SELECT 2")) {
            assertThat(StatementKind.of(sql)).as(sql).isEqualTo(StatementKind.INVALID);
        }
    }

    // the records of a sealed type
    private static Set<Class<?>> forms(final Class<?> type) {
        if (!type.isSealed()) {
            return Set.of(type);
        }
        final Set<Class<?>> forms = new HashSet<>();
        for (final Class<?> permitted : type.getPermittedSubclasses()) {
            forms.addAll(forms(permitted));
        }
        return forms;
    }
}
