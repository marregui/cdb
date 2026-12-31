package dev.marregui.cdb.server;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.PGResultSetMetaData;

import dev.marregui.cdb.Cdb;
import dev.marregui.cdb.CdbResult;
import dev.marregui.cdb.CdbType;
import dev.marregui.cdb.internal.json.Json;
import dev.marregui.cdb.internal.json.JsonPath;
import dev.marregui.cdb.internal.server.wire.ArrowReader;

import static org.assertj.core.api.Assertions.assertThat;

/// A NULL BOOLEAN between true and false through every way in and out of the server: SQL, bound parameters over HTTP
/// and pgwire, line protocol, JSON lines, JSON, NDJSON, Arrow, and a backup taken over HTTP.
class NullBooleanWireTest {

    private static final InetSocketAddress BIND = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
    // The limit only bounds a hung local HTTP connection.
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final List<Boolean> VALUES = Collections.unmodifiableList(
            Arrays.asList(null, true, false, null, false, true, null));

    @TempDir
    private Path root;

    /// NULL, true and false go in through each way and come out of each way equal.
    @Test
    void everyWayInKeepsNullForEveryWayOut() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final PgServer pg = PgServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            final List<String> tables = List.of("by_exec", "by_param", "by_write", "by_null", "by_absence",
                    "by_pg_text", "by_pg_binary");
            for (final String table : tables) {
                create(cdb, table);
            }
            final StringBuilder lines = new StringBuilder();
            final StringBuilder nulls = new StringBuilder();
            final StringBuilder absences = new StringBuilder();
            for (int i = 0; i < VALUES.size(); i++) {
                final Boolean value = VALUES.get(i);
                assertStatus(200, get(client, server, "/exec",
                        "INSERT INTO by_exec VALUES (" + i + ", 1, " + value + ')'));
                assertStatus(200, post(client, server, "/query", "{\"sql\":\"INSERT INTO by_param (ts, n, b)"
                        + " VALUES ($1,1,$2)\",\"params\":[" + i + ',' + value + "]}"));
                lines.append("by_write n=1i").append(value == null ? "" : ",b=" + value).append(' ')
                        .append(i * 1_000L).append('\n');
                nulls.append("{\"ts\":").append(i).append(",\"n\":1,\"b\":").append(value).append("}\n");
                absences.append("{\"ts\":").append(i).append(",\"n\":1").append(value == null ? "" : ",\"b\":" + value)
                        .append("}\n");
            }
            assertStatus(204, post(client, server, "/write", lines.toString()));
            assertStatus(204, post(client, server, "/ingest/by_null", nulls.toString()));
            assertStatus(204, post(client, server, "/ingest/by_absence", absences.toString()));
            pgInsert(pg, "by_pg_text", false);
            pgInsert(pg, "by_pg_binary", true);
            for (final String table : tables) {
                final String sql = "SELECT b FROM " + table;
                assertThat(embedded(cdb, table)).as(table).isEqualTo(VALUES);
                assertDataset(get(client, server, "/exec", sql));
                assertDataset(post(client, server, "/query", sql));
                final HttpResponse<String> rows = post(client, server, "/query?format=ndjson", sql);
                assertStatus(200, rows);
                // the first line is the header
                assertThat(rows.body().lines().skip(1)).as(table)
                        .containsExactlyElementsOf(VALUES.stream().map(value -> "[" + value + ']').toList());
                assertThat(pgSelect(pg, table, false)).as(table).isEqualTo(VALUES);
                assertThat(pgSelect(pg, table, true)).as(table).isEqualTo(VALUES);
            }
        }
    }

    /// A column that line protocol or JSON lines makes is NULL in the rows before it, which had no such field.
    @Test
    void aColumnMadeByAWriteIsNullInTheRowsWithoutIt() throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            assertStatus(204, post(client, server, "/write", "lines n=1i 1000\nlines n=1i,b=t 2000\n"));
            assertStatus(204, post(client, server, "/write", "lines n=1i,b=f 3000\nlines n=1i 4000\n"));
            assertStatus(204, post(client, server, "/ingest/documents", "{\"ts\":1,\"n\":1}\n{\"ts\":2,\"b\":true}\n"));
            assertStatus(204, post(client, server, "/ingest/documents",
                    "{\"ts\":3,\"b\":false}\n{\"ts\":4,\"n\":1}\n"));
            for (final String table : List.of("lines", "documents")) {
                assertThat(embedded(cdb, table)).as(table).containsExactly(null, true, false, null);
            }
        }
    }

    /// Batches of one Arrow answer each say which of their rows are NULL; one without a NULL sends no validity bitmap.
    @Test
    void arrowTellsNullFromFalseInEveryBatch() throws Exception {
        final int rows = 5_000;
        final int filledFrom = 3_000;
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            create(cdb, "many");
            cdb.run("INSERT INTO many SELECT x, x, CASE WHEN x % 3 = 1 THEN true WHEN x % 3 = 2 OR x > " + filledFrom
                    + " THEN false ELSE NULL END FROM long_sequence(" + rows + ")");
            final HttpRequest request = request(server, "/arrow")
                    .POST(HttpRequest.BodyPublishers.ofString("SELECT b FROM many")).build();
            final HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.statusCode()).isEqualTo(200);
            final ArrowReader.Stream stream = ArrowReader.read(response.body());
            assertThat(stream.columns()).containsExactly(new ArrowReader.Column("b", CdbType.BOOLEAN));
            assertThat(stream.rows()).hasSize(rows);
            for (int i = 0; i < rows; i++) {
                final int x = i + 1;
                final Boolean value = x % 3 == 0 && x <= filledFrom ? null : Boolean.valueOf(x % 3 == 1);
                assertThat(stream.rows().get(i).getFirst()).as("row %d", i).isEqualTo(value);
            }
            assertThat(stream.batchRows()).hasSizeGreaterThan(3);
            int from = 0;
            for (int b = 0; b < stream.batchRows().size(); b++) {
                assertThat(stream.validityBytes().get(b) > 0).as("batch %d", b).isEqualTo(from + 2 < filledFrom);
                from += stream.batchRows().get(b);
            }
        }
    }

    /// A NULL parameter of type BOOLEAN is NULL in a query's answer over pgwire and over HTTP, also in binary.
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aNullParameterComesBackNull(final boolean binary) throws Exception {
        try (final Cdb cdb = Cdb.open(root);
             final CdbServer server = CdbServer.start(cdb, BIND);
             final PgServer pg = PgServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient();
             final Connection connection = connect(pg, binary);
             final PreparedStatement query = connection.prepareStatement("SELECT cast(? AS BOOLEAN) b")) {
            for (final Boolean value : VALUES) {
                query.setObject(1, value, Types.BOOLEAN);
                try (final ResultSet rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getObject(1)).isEqualTo(value);
                }
                final HttpResponse<String> answer = post(client, server, "/query",
                        "{\"sql\":\"SELECT cast($1 AS BOOLEAN) b\",\"params\":[" + value + "]}");
                assertStatus(200, answer);
                assertThat(member(answer, "$.dataset[0][0]")).isEqualTo(String.valueOf(value));
            }
        }
    }

    /// A backup taken over HTTP and opened holds the NULLs, in a table whose BOOLEAN was there from the start and in
    /// one whose BOOLEAN was added to rows that had none.
    @Test
    void aBackupKeepsNull() throws Exception {
        final Path backup = root.resolve("backup");
        try (final Cdb cdb = Cdb.open(root.resolve("live"));
             final CdbServer server = CdbServer.start(cdb, BIND);
             final HttpClient client = HttpClient.newHttpClient()) {
            create(cdb, "made");
            cdb.run("CREATE TABLE added (ts TIMESTAMP, n LONG) TIMESTAMP(ts) PARTITION BY DAY");
            cdb.run("INSERT INTO added VALUES (0, 1)");
            cdb.run("ALTER TABLE added ADD COLUMN b BOOLEAN");
            for (int i = 0; i < VALUES.size(); i++) {
                cdb.run("INSERT INTO made VALUES (" + i + ", 1, " + VALUES.get(i) + ')');
                if (i > 0) {
                    cdb.run("INSERT INTO added VALUES (" + i + ", 1, " + VALUES.get(i) + ')');
                }
            }
            assertStatus(200, get(client, server, "/exec", "BACKUP TO '" + backup + '\''));
        }
        try (final Cdb cdb = Cdb.open(backup)) {
            assertThat(embedded(cdb, "made")).isEqualTo(VALUES);
            assertThat(embedded(cdb, "added")).isEqualTo(VALUES);
        }
    }

    private static void assertDataset(final HttpResponse<String> answer) {
        assertStatus(200, answer);
        assertThat(member(answer, "$.columns[0].type")).isEqualTo("\"BOOLEAN\"");
        for (int i = 0; i < VALUES.size(); i++) {
            assertThat(member(answer, "$.dataset[" + i + "][0]")).isEqualTo(String.valueOf(VALUES.get(i)));
        }
    }

    private static void assertStatus(final int status, final HttpResponse<String> response) {
        assertThat(response.statusCode()).as("%s", response.body()).isEqualTo(status);
    }

    // the driver sends and asks for a BOOLEAN in binary only when told to
    private static Connection connect(final PgServer server, final boolean binary) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + server.port()
                + "/qdb?connectTimeout=5&socketTimeout=30&prepareThreshold=-1&binaryTransfer=" + binary
                + (binary ? "&binaryTransferEnable=BOOL" : ""), "admin", "quest");
    }

    private static void create(final Cdb cdb, final String table) {
        cdb.run("CREATE TABLE " + table + " (ts TIMESTAMP, n LONG, b BOOLEAN) TIMESTAMP(ts) PARTITION BY DAY");
    }

    private static List<Boolean> embedded(final Cdb cdb, final String table) {
        final CdbResult rows = cdb.run("SELECT b FROM " + table);
        final List<Boolean> values = new ArrayList<>();
        for (int row = 0; row < rows.rowCount(); row++) {
            values.add(rows.isNull(row, 0) ? null : Boolean.valueOf(rows.getBoolean(row, 0)));
        }
        return values;
    }

    private static HttpResponse<String> get(
            final HttpClient client,
            final CdbServer server,
            final String path,
            final String sql
    ) throws Exception {
        final String query = "?query=" + URLEncoder.encode(sql, StandardCharsets.UTF_8);
        return client.send(request(server, path + query).build(), HttpResponse.BodyHandlers.ofString());
    }

    /// The JSON text of the value `path` names in the body of `response`, read by the server's own JSON reader.
    private static String member(final HttpResponse<String> response, final String path) {
        final byte[] body = response.body().getBytes(StandardCharsets.UTF_8);
        final long span = new Json().find(body, 0, body.length, JsonPath.parse(path));
        assertThat(span).as("%s in %s", path, response.body()).isNotEqualTo(Json.ABSENT);
        return new String(body, Json.start(span), Json.end(span) - Json.start(span), StandardCharsets.UTF_8);
    }

    private static void pgInsert(final PgServer server, final String table, final boolean binary) throws SQLException {
        try (final Connection connection = connect(server, binary);
             final PreparedStatement insert = connection.prepareStatement(
                     "INSERT INTO " + table + " (ts, n, b) VALUES (?, 1, ?)")) {
            for (int i = 0; i < VALUES.size(); i++) {
                insert.setLong(1, i);
                insert.setObject(2, VALUES.get(i), Types.BOOLEAN);
                assertThat(insert.executeUpdate()).isOne();
            }
        }
    }

    private static List<Boolean> pgSelect(final PgServer server, final String table, final boolean binary)
            throws SQLException {
        try (final Connection connection = connect(server, binary);
             final PreparedStatement query = connection.prepareStatement("SELECT b FROM " + table);
             final ResultSet rows = query.executeQuery()) {
            assertThat(rows.getMetaData().unwrap(PGResultSetMetaData.class).getFormat(1)).isEqualTo(binary ? 1 : 0);
            final List<Boolean> values = new ArrayList<>();
            while (rows.next()) {
                final boolean value = rows.getBoolean(1);
                values.add(rows.wasNull() ? null : Boolean.valueOf(value));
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
        return client.send(request(server, path).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpRequest.Builder request(final CdbServer server, final String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).timeout(TIMEOUT);
    }
}
