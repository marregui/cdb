package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.sql.Ast;
import dev.marregui.cdb.internal.sql.Parser;
import dev.marregui.cdb.internal.store.schema.PartitionAction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Each kind of statement through the Java API, HTTP and the PostgreSQL wire, every one on a store of its own: the same
/// rows, the same counts, and the same refusals.
class SameAnswerTest {

    private static final InetSocketAddress BIND = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    // stands for a folder of the store the statement runs on
    private static final String FOLDER = "{folder}";

    // one history of a store, in order. A view is refreshed before it is read: a read that had to compute has the
    // store keep the rows in the background, which a refresh after it would count or not
    private static final List<String> HISTORY = List.of(
            "CREATE TABLE t (ts TIMESTAMP, city SYMBOL, temp DOUBLE, n LONG, ok BOOLEAN, doc JSON) TIMESTAMP(ts)"
                    + " PARTITION BY DAY",
            "CREATE TABLE IF NOT EXISTS t (ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY",
            "INSERT INTO t VALUES ('2026-06-01T01:00:00.000000Z', 'Bern', 20.5, 1, true, '{\"a\":1}'),"
                    + " ('2026-06-01T02:00:00.000001Z', 'Cadiz', NULL, 2, NULL, NULL),"
                    + " ('2026-06-02T01:00:00.000000Z', NULL, -3.25, NULL, false, '{\"a\":2}'),"
                    + " ('2026-06-03T01:00:00.000000Z', 'Bern', 31.5, 4, true, '{\"a\":3}'),"
                    + " ('2026-06-04T01:00:00.000000Z', 'Cadiz', 1.5, 5, true, NULL)",
            "SELECT ts, city, temp, n, ok FROM t",
            "t",
            "INSERT INTO t (ts, city, n) SELECT dateadd('h', 1, ts), city, n + 10 FROM t WHERE n < 3",
            "WITH hot AS (SELECT * FROM t WHERE temp > 0) SELECT city, count(*) c, max(temp) m FROM hot GROUP BY city"
                    + " ORDER BY city",
            "SELECT n FROM t WHERE n < 3 UNION ALL SELECT n FROM t WHERE n > 3 ORDER BY n",
            "SELECT city FROM t EXCEPT SELECT city FROM t WHERE temp > 2",
            "SELECT a.ts, a.n, b.n m FROM t a LEFT JOIN t b ON a.city = b.city AND b.n > 3 ORDER BY a.ts, b.n",
            "SELECT a.ts, a.n, b.n m FROM t a ASOF JOIN t b ON a.city = b.city",
            "SELECT ts, count(*) c, avg(temp) a FROM t SAMPLE BY 1d",
            "SELECT ts, city, n FROM t LATEST ON ts PARTITION BY city ORDER BY city",
            "SELECT ts, row_number() OVER (PARTITION BY city ORDER BY ts) r FROM t ORDER BY ts",
            "SELECT x, x * 0.5 half FROM long_sequence(4)",
            "SELECT n FROM t WHERE n = 99",
            "EXPLAIN SELECT count(*) FROM t WHERE ts IN '2026-06-01'",
            "EXPLAIN DELETE FROM t WHERE n = 1",
            "UPDATE t SET temp = 7.5, ok = NULL WHERE n = 1",
            "SELECT ts, temp, ok FROM t WHERE n = 1",
            "INSERT INTO t REPLACE WHERE ts IN '2026-06-02' SELECT '2026-06-02T09:00:00.000000Z', 'Lugo', 8.5, 90,"
                    + " true, NULL FROM long_sequence(1)",
            "DELETE FROM t WHERE n = 2",
            "SELECT ts, city, n FROM t",
            "ALTER TABLE t ADD COLUMN wind DOUBLE",
            "ALTER TABLE t ADD COLUMN IF NOT EXISTS wind DOUBLE",
            "ALTER TABLE t ADD COLUMN a LONG GENERATED ALWAYS AS (cast(doc ->> 'a' AS LONG)) STORED",
            "SELECT ts, wind, a FROM t",
            "ALTER TABLE t RENAME COLUMN wind TO gust",
            "ALTER TABLE t DROP COLUMN gust",
            "ALTER TABLE t DROP COLUMN IF EXISTS gust",
            "ALTER TABLE t ALTER COLUMN doc SET SCHEMA ({\"type\":\"object\"}) FOR NEW WRITES",
            "ALTER TABLE t ALTER COLUMN doc VALIDATE SCHEMA",
            "ALTER TABLE t ALTER COLUMN doc DROP SCHEMA",
            "ALTER TABLE t ALTER COLUMN doc SET SCHEMA ({\"type\":\"object\"})",
            "ALTER TABLE t SET TTL 30000 DAYS",
            "ALTER TABLE t SET COMPRESSION ON",
            "ALTER TABLE t SET COMPRESSION OFF",
            "SHOW TABLES",
            "SHOW COLUMNS FROM t",
            "SHOW CREATE TABLE t",
            "SELECT * FROM table_columns('t')",
            "CREATE MATERIALIZED VIEW daily AS SELECT ts, count(*) c, max(n) m FROM t SAMPLE BY 1d",
            "REFRESH MATERIALIZED VIEW daily",
            "SELECT * FROM daily",
            "INSERT INTO t (ts, n) VALUES ('2026-06-01T20:00:00.000000Z', 70)",
            "REFRESH MATERIALIZED VIEW daily",
            "SELECT * FROM daily",
            "REFRESH MATERIALIZED VIEW daily FULL",
            "ALTER MATERIALIZED VIEW daily SET REFRESH ON COMMIT",
            "SELECT * FROM daily",
            "DROP MATERIALIZED VIEW daily",
            "DROP MATERIALIZED VIEW IF EXISTS daily",
            "ALTER TABLE t COMPRESS PARTITION LIST '2026-06-01', '2026-06-02'",
            "ALTER TABLE t DECOMPRESS PARTITION LIST '2026-06-01'",
            "ALTER TABLE t DETACH PARTITION LIST '2026-06-01'",
            "ALTER TABLE t DETACH PARTITION LIST '2026-06-02' TO PARQUET",
            "SELECT ts, n FROM t",
            "ALTER TABLE t ATTACH PARTITION LIST '2026-06-02'",
            "ALTER TABLE t DROP DETACHED PARTITION LIST '2026-06-01'",
            "SELECT ts, n FROM t",
            "ALTER TABLE t DROP PARTITION LIST '2026-06-02', '2025-01-01'",
            "ALTER TABLE t DROP PARTITION WHERE ts < '2026-06-04'",
            "SELECT ts, n FROM t",
            "BACKUP TO '" + FOLDER + "'",
            "TRUNCATE TABLE t",
            "SELECT ts, n FROM t",
            "DROP TABLE t",
            "DROP TABLE IF EXISTS t",
            "SHOW TABLES");

    @TempDir
    private Path root;

    /// The history answers alike statement by statement. It holds every kind of statement and every change of a
    /// partition the parser knows, so a new one fails here until it is added.
    @Test
    void eachStatementAnswersAlike() throws Exception {
        final Set<Class<?>> kinds = new HashSet<>();
        final Set<PartitionAction> actions = EnumSet.noneOf(PartitionAction.class);
        try (final Cdb embedded = Cdb.open(root.resolve("embedded"));
             final Cdb overHttp = Cdb.open(root.resolve("http"));
             final Cdb overPg = Cdb.open(root.resolve("pg"));
             final CdbServer server = CdbServer.start(overHttp, BIND);
             final Http http = new Http();
             final PgServer pg = PgServer.start(overPg, BIND);
             final Connection connection = connect(pg)) {
            for (final String sql : HISTORY) {
                final Ast.Statement parsed = Parser.parse(sql);
                kinds.add(parsed.getClass());
                if (parsed instanceof final Ast.DropPartition change) {
                    actions.add(change.action());
                }
                final Answer expected = answer(embedded.run(in(sql, "embedded")));
                assertThat(answer(http.exec(server.port(), in(sql, "http"), ""))).as("HTTP: %s", sql)
                        .isEqualTo(expected);
                final Answer wire = answer(connection, in(sql, "pg"));
                // the wire carries the count of these three alone
                final boolean counted = parsed instanceof Ast.Insert || parsed instanceof Ast.Update
                        || parsed instanceof Ast.Delete;
                assertThat(wire).as("PostgreSQL wire: %s", sql)
                        .isEqualTo(expected.rows().isEmpty() && !counted ? new Answer(List.of(), 0L) : expected);
            }
        }
        assertThat(kinds).containsExactlyInAnyOrder(Ast.Statement.class.getPermittedSubclasses());
        assertThat(actions).containsExactlyInAnyOrder(PartitionAction.values());
    }

    /// A refused statement gives the same message through each, and the connection runs the next one.
    @ParameterizedTest
    @ValueSource(strings = {
        "SELECT FROM",
        "SELECT * FROM absent",
        "SELECT absent FROM t",
        "SELECT absent(n) FROM t",
        "SELECT n + 'x' FROM t",
        "SELECT n FROM t GROUP BY ts",
        "CREATE TABLE t (ts TIMESTAMP) TIMESTAMP(ts) PARTITION BY DAY",
        "INSERT INTO t VALUES (1)",
        "UPDATE t SET ts = 1",
        "DELETE FROM absent",
        "ALTER TABLE t DROP COLUMN ts",
        "ALTER TABLE t DROP PARTITION LIST 'x'",
        "DROP TABLE absent",
        "TRUNCATE TABLE absent",
        "REFRESH MATERIALIZED VIEW absent",
        "DROP MATERIALIZED VIEW absent",
        "SHOW COLUMNS FROM absent"
    })
    void eachRefusalIsAlike(final String sql) throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final Http http = new Http();
             final PgServer pg = PgServer.start(cdb, BIND);
             final Connection connection = connect(pg)) {
            cdb.run("CREATE TABLE t (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO t VALUES (1, 1)");
            final String message = refusal(cdb, sql);
            final HttpResponse<String> refused = http.exec(server.port(), sql, "");
            assertThat(refused.statusCode()).isEqualTo(400);
            assertThat(member(refused.body(), "$.error")).isEqualTo(message);
            assertThatThrownBy(() -> answer(connection, sql)).isInstanceOf(SQLException.class)
                    .hasMessageContaining(message);
            final Answer rows = new Answer(List.of(List.of("n"), List.of("1")), -1L);
            assertThat(answer(http.exec(server.port(), "SELECT n FROM t", ""))).isEqualTo(rows);
            assertThat(answer(connection, "SELECT n FROM t")).isEqualTo(rows);
        }
    }

    private String in(final String sql, final String store) {
        return sql.replace(FOLDER, root.resolve(store + "-backup").toString());
    }

    private static String refusal(final Cdb cdb, final String sql) {
        try {
            cdb.run(sql);
        } catch (final CdbException e) {
            return e.getMessage();
        }
        throw new AssertionError("not refused [sql=" + sql + ']');
    }

    private static Connection connect(final PgServer server) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.port()
                + "/qdb?connectTimeout=5&socketTimeout=30", "admin", "quest");
    }

    private static Answer answer(final CdbResult result) {
        final List<List<String>> rows = new ArrayList<>();
        if (result.columnCount() > 0) {
            final List<String> names = new ArrayList<>();
            for (int column = 0; column < result.columnCount(); column++) {
                names.add(result.columnName(column));
            }
            rows.add(names);
        }
        for (int row = 0; row < result.rowCount(); row++) {
            final List<String> cells = new ArrayList<>();
            for (int column = 0; column < result.columnCount(); column++) {
                cells.add(result.isNull(row, column) ? null : cell(result, row, column));
            }
            rows.add(cells);
        }
        return new Answer(rows, result.updateCount());
    }

    private static String cell(final CdbResult result, final int row, final int column) {
        return switch (result.type(column)) {
            case LONG -> Long.toString(result.getLong(row, column));
            case DOUBLE -> Double.toString(result.getDouble(row, column));
            case BOOLEAN -> Boolean.toString(result.getBoolean(row, column));
            case TIMESTAMP -> Instant.EPOCH.plus(result.getLong(row, column), ChronoUnit.MICROS).toString();
            case SYMBOL, VARCHAR, JSON -> result.getText(row, column);
            case TIMESTAMP_NS, UUID, BINARY, DOUBLE_ARRAY, LONG_ARRAY ->
                    throw new AssertionError("no reader for the type [type=" + result.type(column) + ']');
        };
    }

    private static Answer answer(final HttpResponse<String> response) {
        final String body = response.body();
        assertThat(response.statusCode()).as(body).isEqualTo(200);
        if (!has(body, "$.columns")) {
            return new Answer(List.of(), has(body, "$.updated") ? Long.parseLong(member(body, "$.updated")) : 0L);
        }
        final List<List<String>> rows = new ArrayList<>();
        final List<String> names = new ArrayList<>();
        final List<String> types = new ArrayList<>();
        while (has(body, "$.columns[" + names.size() + ']')) {
            final String column = "$.columns[" + names.size() + "].";
            names.add(member(body, column + "name"));
            types.add(member(body, column + "type"));
        }
        rows.add(names);
        while (has(body, "$.dataset[" + (rows.size() - 1) + ']')) {
            final String row = "$.dataset[" + (rows.size() - 1) + "][";
            final List<String> cells = new ArrayList<>();
            for (int column = 0; column < names.size(); column++) {
                final String text = member(body, row + column + ']');
                cells.add(text != null && "TIMESTAMP".equals(types.get(column)) ? Instant.parse(text).toString()
                        : text);
            }
            rows.add(cells);
        }
        return new Answer(rows, -1L);
    }

    private static boolean has(final String body, final String path) {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return new Json().find(bytes, 0, bytes.length, JsonPath.parse(path)) != Json.ABSENT;
    }

    // the value path names in body, a string without its quotes and escapes; null for null
    private static String member(final String body, final String path) {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        final long span = new Json().find(bytes, 0, bytes.length, JsonPath.parse(path));
        assertThat(span).as("%s in %s", path, body).isNotEqualTo(Json.ABSENT);
        final String text = new String(bytes, Json.start(span), Json.end(span) - Json.start(span),
                StandardCharsets.UTF_8);
        if (text.charAt(0) == '"') {
            return text.substring(1, text.length() - 1).translateEscapes();
        }
        return "null".equals(text) ? null : text;
    }

    private static Answer answer(final Connection connection, final String sql) throws SQLException {
        try (final Statement statement = connection.createStatement()) {
            if (!statement.execute(sql)) {
                return new Answer(List.of(), statement.getUpdateCount());
            }
            try (final ResultSet result = statement.getResultSet()) {
                final ResultSetMetaData columns = result.getMetaData();
                final List<List<String>> rows = new ArrayList<>();
                final List<String> names = new ArrayList<>();
                for (int column = 1; column <= columns.getColumnCount(); column++) {
                    names.add(columns.getColumnName(column));
                }
                rows.add(names);
                while (result.next()) {
                    final List<String> cells = new ArrayList<>();
                    for (int column = 1; column <= names.size(); column++) {
                        cells.add(cell(result, columns.getColumnType(column), column));
                    }
                    rows.add(cells);
                }
                return new Answer(rows, -1L);
            }
        }
    }

    private static String cell(final ResultSet result, final int type, final int column) throws SQLException {
        final String text = result.getString(column);
        if (text == null) {
            return null;
        }
        return switch (type) {
            case Types.BIT, Types.BOOLEAN -> Boolean.toString(result.getBoolean(column));
            case Types.DOUBLE -> Double.toString(result.getDouble(column));
            case Types.TIMESTAMP -> result.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC).toString();
            default -> text;
        };
    }

    // the column names and then the rows, every value as text; no rows at all for a statement that answers a count
    private record Answer(List<List<String>> rows, long count) {
    }
}
