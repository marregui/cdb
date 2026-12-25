package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.PGResultSetMetaData;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbAppender;
import dev.marregui.cdb.CdbException;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.UuidSamples;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonPath;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// UUID through every door, in and out: SQL, the embedded appender, line protocol, JSON lines, bound parameters over
/// HTTP and pgwire in text and in binary, a detached partition in both formats, and a backup.
class UuidWireTest {

    private static final InetSocketAddress BIND = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    private static final long SEED = Long.getLong("cdb.uuid.wire.seed", System.nanoTime());
    // The limit only bounds a hung local HTTP connection.
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @TempDir
    private Path root;

    /// NULL, NULL's pattern, Nil, Max, the edges of each half and random UUIDs go in through each door and come out of
    /// each door equal, the pattern as NULL.
    @Test
    void everyValueCrossesEveryDoor() throws Exception {
        final List<UUID> values = values();
        final List<UUID> expected = values.stream().map(UuidSamples::stored).toList();
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final PgServer pg = PgServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            final List<String> tables = List.of("by_sql", "by_param", "by_write", "by_ingest", "by_embedded",
                    "by_text", "by_pg_text", "by_pg_binary");
            for (final String table : tables) {
                create(cdb, table);
            }
            final StringBuilder lines = new StringBuilder();
            final StringBuilder documents = new StringBuilder();
            try (final CdbAppender appender = cdb.appender()) {
                for (int i = 0; i < values.size(); i++) {
                    final UUID value = values.get(i);
                    cdb.run("INSERT INTO by_sql VALUES (" + i + ", " + literal(value) + ')');
                    assertStatus(200, post(client, server, "/query", "{\"sql\":\"INSERT INTO by_param (ts, u)"
                            + " VALUES ($1,$2)\",\"params\":[" + i + ',' + json(value) + "]}"));
                    lines.append("by_write n=1i").append(value == null ? "" : ",u=" + json(value)).append(' ')
                            .append(i * 1_000L).append('\n');
                    documents.append("{\"ts\":").append(i).append(",\"u\":").append(json(value)).append("}\n");
                    appender.table("by_embedded").uuidColumn("u", value).at(i);
                    appender.table("by_text");
                    if (value != null) {
                        appender.stringColumn("u", value.toString());
                    }
                    appender.longColumn("n", 1L).at(i);
                }
            }
            assertStatus(204, post(client, server, "/write", lines.toString()));
            assertStatus(204, post(client, server, "/ingest/by_ingest", documents.toString()));
            pgInsert(pg, "by_pg_text", false, values);
            pgInsert(pg, "by_pg_binary", true, values);
            for (final String table : tables) {
                assertThat(embedded(cdb, table)).as("%s [seed=%d]", table, SEED).isEqualTo(expected);
                final HttpResponse<String> answer = post(client, server, "/query", "SELECT u FROM " + table);
                assertStatus(200, answer);
                assertThat(member(answer, "$.columns[0].type")).isEqualTo("\"UUID\"");
                for (int i = 0; i < expected.size(); i++) {
                    assertThat(member(answer, "$.dataset[" + i + "][0]")).isEqualTo(json(expected.get(i)));
                }
                assertThat(pgSelect(pg, table, false)).as("%s [seed=%d]", table, SEED).isEqualTo(expected);
                assertThat(pgSelect(pg, table, true)).as("%s [seed=%d]", table, SEED).isEqualTo(expected);
            }
        }
    }

    /// A partition detached in either format, a backup taken while it is detached, and the partition attached in the
    /// restored store keep every value.
    @ParameterizedTest
    @ValueSource(strings = {"", " TO PARQUET"})
    void survivesDetachBackupAndAttach(final String format) {
        final List<UUID> values = values();
        final List<UUID> expected = values.stream().map(UuidSamples::stored).toList();
        final Path backup = root.resolve("backup");
        try (final Cdb cdb = Cdb.open(root.resolve("live"))) {
            create(cdb, "probe");
            try (final CdbAppender appender = cdb.appender()) {
                for (int i = 0; i < values.size(); i++) {
                    appender.table("probe").uuidColumn("u", values.get(i)).at(i);
                }
                // a second day, so the first is not the newest one
                appender.table("probe").longColumn("n", 1L).at(Duration.ofDays(1).toNanos() / 1_000L);
            }
            assertThat(cdb.run("ALTER TABLE probe DETACH PARTITION LIST '1970-01-01'" + format).updateCount()).isOne();
            assertThat(cdb.run("SELECT u FROM probe").rowCount()).isOne();
            cdb.run("BACKUP TO '" + backup + '\'');
            assertThat(cdb.run("ALTER TABLE probe ATTACH PARTITION LIST '1970-01-01'").updateCount()).isOne();
            assertThat(embedded(cdb, "probe").subList(0, expected.size())).as("seed=%d", SEED).isEqualTo(expected);
            cdb.run("BACKUP TO '" + root.resolve("whole") + '\'');
        }
        for (final String restored : List.of("backup", "whole")) {
            try (final Cdb cdb = Cdb.open(root.resolve(restored))) {
                if (restored.equals("backup")) {
                    cdb.run("ALTER TABLE probe ATTACH PARTITION LIST '1970-01-01'");
                }
                assertThat(embedded(cdb, "probe").subList(0, expected.size())).as("%s [seed=%d]", restored, SEED)
                        .isEqualTo(expected);
            }
        }
    }

    /// Text that is no UUID is refused through every door that writes, naming the column, and writes nothing.
    @Test
    void malformedTextIsRefusedByColumn() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final PgServer pg = PgServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient();
             final Connection connection = connect(pg, "")) {
            create(cdb, "probe");
            for (final HttpResponse<String> refused : List.of(
                    post(client, server, "/write", "probe u=\"nope\" 1000"),
                    post(client, server, "/ingest/probe", "{\"ts\":1,\"u\":\"nope\"}"),
                    post(client, server, "/query", "INSERT INTO probe (ts, u) VALUES (1, 'nope')"),
                    post(client, server, "/query",
                            "{\"sql\":\"INSERT INTO probe (ts, u) VALUES ($1,$2)\",\"params\":[1,\"nope\"]}"))) {
                assertStatus(400, refused);
                assertThat(refused.body()).contains("column=u", "nope");
            }
            try (final PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO probe (ts, u) VALUES (1, ?)")) {
                insert.setString(1, "nope");
                assertThatThrownBy(insert::executeUpdate).isInstanceOf(SQLException.class)
                        .hasMessageContaining("column=u");
            }
            try (final CdbAppender appender = cdb.appender()) {
                assertThatThrownBy(() -> {
                    appender.table("probe").stringColumn("u", "nope").at(1);
                    appender.flush();
                }).isInstanceOf(CdbException.class).hasMessageContaining("column=u");
            }
            assertThat(cdb.run("SELECT * FROM probe").rowCount()).isZero();
        }
    }

    /// Line protocol never creates a UUID column: a new field whose text is a UUID is a VARCHAR.
    @Test
    void lineProtocolCreatesNoUuidColumn() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            create(cdb, "probe");
            assertStatus(204, post(client, server, "/write", "probe fresh=\"" + UuidSamples.MAX + "\" 1000"));
            assertStatus(204, post(client, server, "/write", "made u=\"" + UuidSamples.MAX + "\" 1000"));
            assertThat(cdb.run("SELECT fresh FROM probe").type(0)).isEqualTo(CdbType.VARCHAR);
            assertThat(cdb.run("SELECT u FROM made").type(0)).isEqualTo(CdbType.VARCHAR);
        }
    }

    /// A pgwire parameter compared with a UUID column finds its row as a UUID in text and in binary and as text, and a
    /// NULL parameter, typed or not, is NULL.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void boundParametersCompare(final boolean binary) throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final PgServer pg = PgServer.start(cdb, BIND);
             final Connection connection = connect(pg, "&prepareThreshold=1&binaryTransfer=" + binary)) {
            create(cdb, "probe");
            pgInsert(pg, "probe", binary, UuidSamples.SORTED);
            try (final PreparedStatement query = connection.prepareStatement("SELECT u FROM probe WHERE u = ?")) {
                for (final UUID value : UuidSamples.SORTED) {
                    query.setObject(1, value);
                    assertThat(column(query)).containsExactly(value);
                    query.setString(1, value.toString());
                    assertThat(column(query)).containsExactly(value);
                }
                query.setNull(1, Types.OTHER);
                assertThat(column(query)).isEmpty();
            }
            try (final PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO probe (ts, u) VALUES (?, ?)")) {
                insert.setLong(1, 1_000L);
                insert.setNull(2, Types.OTHER);
                assertThat(insert.executeUpdate()).isOne();
            }
            assertThat(cdb.run("SELECT u FROM probe WHERE u IS NULL").rowCount()).isOne();
        }
    }

    private static List<UUID> values() {
        final Random random = new Random(SEED);
        final List<UUID> values = new ArrayList<>(UuidSamples.SORTED);
        values.add(null);
        values.add(UuidSamples.NULL);
        for (int i = 0; i < 20; i++) {
            values.add(new UUID(random.nextLong(), random.nextLong()));
        }
        System.out.println("UuidWireTest seed: -Dcdb.uuid.wire.seed=" + SEED);
        return values;
    }

    private static void create(final Cdb cdb, final String table) {
        cdb.run("CREATE TABLE " + table + " (ts TIMESTAMP, u UUID) TIMESTAMP(ts) PARTITION BY DAY");
        cdb.run("ALTER TABLE " + table + " ADD COLUMN n LONG");
    }

    private static String literal(final UUID value) {
        return value == null ? "NULL, 1" : '\'' + value.toString() + "', 1";
    }

    private static String json(final UUID value) {
        return value == null ? "null" : '"' + value.toString() + '"';
    }

    private static List<UUID> embedded(final Cdb cdb, final String table) {
        final CdbResult rows = cdb.run("SELECT u FROM " + table + " ORDER BY ts");
        final List<UUID> values = new ArrayList<>();
        for (int row = 0; row < rows.rowCount(); row++) {
            final UUID value = rows.getUuid(row, 0);
            assertThat(rows.isNull(row, 0)).isEqualTo(value == null);
            if (value != null) {
                assertThat(rows.getUuidHigh(row, 0)).isEqualTo(value.getMostSignificantBits());
                assertThat(rows.getUuidLow(row, 0)).isEqualTo(value.getLeastSignificantBits());

            }
            values.add(value);
        }
        return values;
    }

    private static Connection connect(final PgServer server, final String options) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.port()
                + "/qdb?connectTimeout=5&socketTimeout=30" + options, "admin", "quest");
    }

    // the driver sends and asks for a UUID in binary only when its binary transfer is on
    private static void pgInsert(
            final PgServer server,
            final String table,
            final boolean binary,
            final List<UUID> values
    ) throws SQLException {
        try (final Connection connection = connect(server, "&binaryTransfer=" + binary);
             final PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO " + table + " (ts, u) VALUES (?, ?)")) {
            for (int i = 0; i < values.size(); i++) {
                insert.setLong(1, i);
                insert.setObject(2, values.get(i), Types.OTHER);
                assertThat(insert.executeUpdate()).isOne();
            }
        }
    }

    private static List<UUID> pgSelect(final PgServer server, final String table, final boolean binary)
            throws SQLException {
        try (final Connection connection = connect(server, "&prepareThreshold=-1&binaryTransfer=" + binary);
             final PreparedStatement query = connection.prepareStatement("SELECT u FROM " + table);
             final ResultSet rows = query.executeQuery()) {
            assertThat(rows.getMetaData().getColumnTypeName(1)).isEqualTo("uuid");
            assertThat(rows.getMetaData().unwrap(PGResultSetMetaData.class).getFormat(1)).isEqualTo(binary ? 1 : 0);
            final List<UUID> values = new ArrayList<>();
            while (rows.next()) {
                values.add(rows.getObject(1, UUID.class));
            }
            return values;
        }
    }

    private static List<UUID> column(final PreparedStatement query) throws SQLException {
        try (final ResultSet rows = query.executeQuery()) {
            final List<UUID> values = new ArrayList<>();
            while (rows.next()) {
                values.add(rows.getObject(1, UUID.class));
            }
            return values;
        }
    }

    private static HttpResponse<String> post(
            final HttpClient client,
            final CdbServer server,
            final String path,
            final String body
    ) throws Exception {
        final HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .timeout(TIMEOUT).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertStatus(final int status, final HttpResponse<String> response) {
        assertThat(response.statusCode()).as("%s", response.body()).isEqualTo(status);
    }

    /// The JSON text of the value `path` names in the body of `response`, read by the server's own JSON reader.
    private static String member(final HttpResponse<String> response, final String path) {
        final byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
        final long span = new Json().find(body, 0, body.length, JsonPath.parse(path));
        assertThat(span).as("%s in %s", path, response.body()).isNotEqualTo(Json.ABSENT);
        return new String(body, Json.start(span), Json.end(span) - Json.start(span), StandardCharsets.UTF_8);
    }
}
